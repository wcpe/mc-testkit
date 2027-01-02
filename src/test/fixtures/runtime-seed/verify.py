"""Linux 实服对照。仅使用本轮新建的用户目录、消费工程和端口。"""

import hashlib
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import tempfile
import time
from pathlib import Path
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
GRADLE = Path(os.environ["GRADLE_HOME"]) / "bin/gradle"
PROBES = Path(os.environ["PROBE_DIR"])
PORT = int(os.environ["FIRST_PORT"])
TREES = ("libraries", "versions", "cache", "assets")
SCAN = "cache/taboolib/sample/binary/classes.bin"
PROPS = """server-ip=127.0.0.1
generate-structures=false
level-seed=123
view-distance=3
simulation-distance=3
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:grass_block","height":2}]}
"""
ROOT = Path(os.environ["SEED_WORK"]).resolve()
HOME = ROOT / "gradle"
DATA = ROOT / "data"
STORE = HOME / "caches/mc-testkit-runtime/v1"
OUTPUT = ROOT / "measurements.jsonl"


def sha(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def save(**row):
    with OUTPUT.open("a") as log:
        print(json.dumps(row, ensure_ascii=False), file=log)
    print(row, flush=True)


def blocks(path):
    # 同一时点统计整个目录，包括子目录和文件系统块取整。
    total = 0
    for base, _, files in os.walk(path):
        for item in [base, *(os.path.join(base, name) for name in files)]:
            try:
                total += os.stat(item, follow_symlinks=False).st_blocks * 512
            except FileNotFoundError:
                pass  # 采样时服务器可能正在替换临时文件
    return total


def runtime(run):
    return sum(blocks(run / name) for name in TREES)


def objects():
    files = list((STORE / "objects").glob("*/*"))
    check(all(sha(f) == f.name for f in files), "内容对象与摘要不符")
    check(len(files) == len({f.name for f in files}), "重复对象")
    return dict(objects=len(files), unique=sum(f.stat().st_size for f in files), allocated=blocks(STORE))


def bind(port):
    with socket.socket() as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("127.0.0.1", port))
        sock.listen()


def declared(jar):
    result = {}
    with ZipFile(jar) as archive:
        for tree in ("libraries", "versions"):
            for line in archive.read(f"META-INF/{tree}.list").decode().splitlines():
                digest, _, path = line.split("\t")
                result[f"{tree}/{path}"] = digest
    return result


def read_index(path):
    head, data = path.read_bytes().split(b"\n", 1)
    check(head.split()[1].decode() == hashlib.sha256(data).hexdigest(), "索引摘要错误")
    return {name: digest for digest, name in (line.split(" ", 1) for line in data.decode().splitlines())}


def add_projects(base):
    # 从临时消费仓建立两个实际 Git 工作树。主项目的 Git 元数据不参与。
    repo = base / "alpha"
    repo.mkdir(parents=True)
    (base / "beta").mkdir()
    shutil.copy(HERE / "consumer.gradle.kts", repo / "build.gradle.kts")
    (repo / "settings.gradle.kts").write_text('rootProject.name = "probe"\n')
    for name in ("build.gradle.kts", "settings.gradle.kts"):
        shutil.copy(repo / name, base / "beta")

    def git(*args):
        subprocess.run(["git", "-C", repo, "-c", "user.name=fixture", "-c", "user.email=fixture@example.com",
                        *args], check=True)

    git("init", "--quiet")
    git("add", "settings.gradle.kts", "build.gradle.kts")
    git("commit", "--quiet", "--no-gpg-sign", "-m", "测试消费工程")
    for name in ("one", "two"):
        git("worktree", "add", "--detach", base / name)
    for project in base.iterdir():
        (project / "server/cache").mkdir(parents=True)
        (project / "server/server.properties").write_text(PROPS)
        for jar in ("SeedProbe.jar", "SeedPeer.jar"):
            shutil.copy(PROBES / jar, project)


def wrapper(major, home):
    # 在 exec 前暂停，以便排除 Paperclip 启动后生成的文件，并验证并发目录互不影响。
    target = ROOT / str(major)
    (target / "bin").mkdir(parents=True)
    shutil.copy(Path(home) / "release", target)
    java = target / "bin/java"
    java.write_text("""#!/bin/sh
set -eu
echo $$ > probe.pid
date +%s%3N > staged.ms
timeout 240 sh -c 'until test -f go; do sleep 0.05; done'
date +%s%3N > exec.ms
exec "$REAL_JAVA" "$@"
""")
    java.chmod(0o700)


def command(project):
    return [GRADLE, "-g", HOME, "-p", project, "--offline", "--daemon", "--max-workers=2",
            "-Dorg.gradle.jvmargs=-Xmx700m -XX:ActiveProcessorCount=2", "e2eSmoke"]


class Launch:
    def __init__(self, project, kit, platform, jar, port, expected, version, change):
        self.project = project
        self.run = project / "build/mc-testkit/run-main"
        self.result = self.run.parent / "results/smoke.properties"
        self.port = port
        self.expected = expected
        self.kit = kit
        self.jar = jar
        self.version = version
        self.platform = platform
        self.log = ROOT / f"{project.parent.name}-{platform}-{project.name}-{change}.log"
        owner = project.name + ("-changed" if change == "template" else "")
        (project / "server/cache/owner").write_text(owner)
        self.scan = "reuse" if expected == "project" else "rebuild"
        self.owner = owner
        self.reject_scan = change == "reject"
        jdk = "21" if version == "1.21.1" else "17"
        env = {k: v for k, v in os.environ.items() if not k.startswith(("MC_TESTKIT_", "KIT_", "MCBOT_"))}
        env.update(FLAVOR=platform, GAME=version, JDK=jdk, PROBE_PORT=str(port), OWNER=owner,
                   SCAN="rebuild" if self.reject_scan else self.scan,
                   REAL_JAVA=str(Path(env["JAVA21_HOME" if jdk == "21" else "JAVA_HOME"]) / "bin/java"),
                   KIT_CP=str(kit) + os.pathsep + os.environ["KIT_DEPS"], KIT_SHA=sha(kit),
                   HAS_SEED=str(project.parent.name == "seed").lower())
        env["MC_TESTKIT_JAVA_HOME_" + jdk] = str(ROOT / jdk)
        env[f"MC_TESTKIT_E2E_{platform.upper()}_JAR"] = str(jar)
        bind(port)
        for path in [self.run / "staged.ms", self.run / "probe.pid", self.run / "go", project / "prepare.ms", self.result]:
            path.unlink(missing_ok=True)
        with self.log.open("w") as output:
            self.process = subprocess.Popen(command(project), env=env, stdout=output, stderr=subprocess.STDOUT)
        self.pid = None

    def staged(self):
        marker = self.run / "staged.ms"
        if marker.is_file() and marker.stat().st_size:
            self.pid = int((self.run / "probe.pid").read_text())
            return True
        check(self.process.poll() is None, f"准备失败，见 {self.log.name}")
        return False

    def inspect(self):
        run = self.run
        check("server-ip=127.0.0.1" in (run / "server.properties").read_text().splitlines(), "非本地监听")
        check(sha(run / ".mc-testkit-main-server.jar") == sha(self.jar), "启动包摘要错误")
        vanilla = f"cache/mojang_{self.version}.jar"
        check(sha(run / vanilla) == sha(Path(os.environ["VANILLA21" if self.version == "1.21.1" else "VANILLA"])), "原版包错误")
        files = {p.relative_to(run).as_posix(): p for t in TREES for p in (run / t).rglob("*") if p.is_file()}
        check(files.pop("cache/owner").read_text() == self.owner, "模板错误")
        files.pop(vanilla)
        observed = {name: sha(path) for name, path in files.items()}
        expected = declared(self.jar) if self.expected != "cold" else {}
        if self.expected == "project":
            expected[SCAN] = sha(STORE / "objects" / scan_hash[:2] / scan_hash)
        check(observed == expected, f"启动前内容不符 {self.expected} {set(observed.items()) ^ set(expected.items())}")
        for name, digest in observed.items():
            blob = STORE / "objects" / digest[:2] / digest
            check(not files[name].samefile(blob) and sha(blob) == digest, "私有文件未隔离")
        marker = (run / ".mc-testkit-runtime").read_text().split(":")
        if self.project.parent.name == "seed":
            check(len(marker) == 4 and marker[3] == sha(self.jar), "清单与启动包不符")
            self.seed_key = marker[2]
            if self.expected == "seed":
                self.verify_seed()
        self.count = len(files)
        self.restored = sum(p.stat().st_size for p in files.values())
        self.prepare = int((run / "staged.ms").read_text()) - int((self.project / "prepare.ms").read_text())

    def verify_seed(self):
        path = STORE / "seeds" / (self.seed_key + ".index")
        check(read_index(path) == declared(self.jar), "种子与启动包声明不符")

    def finish(self, stage, interrupted):
        global scan_hash
        run = self.run
        log = self.log.read_text()
        check(not Path(f"/proc/{self.pid}").exists(), "服务端进程未退出")
        bind(self.port)
        check("KIT " + sha(self.kit) in log, "插件摘要不符")
        if self.project.parent.name == "seed":
            m = re.search(r"运行库来源：(\S+?)，恢复 (\d+) 个文件", log)
            names = {"cold": "冷启动", "seed": "全局基础种子", "project": "项目清单"}
            check(m and m.groups() == (names[self.expected], str(self.count)), "来源或恢复数不符")
            self.verify_seed()
            overwritten = 0
        else:
            # 旧版在铺模板前已还原 owner，随后同内容被模板覆盖。单列这次额外复制。
            overwritten = len(self.owner.encode()) if self.expected == "project" else 0
            m = re.search(r"已从持久缓存恢复后端 main 的运行库 (\d+) 个文件", log)
            check((int(m[1]) if m else 0) == self.count + bool(overwritten), "旧版恢复数不符")
        if interrupted:
            check(self.process.returncode != 0 and not self.result.exists() and "未写出结果文件" in log, "中断后误报成功")
            save(negative=stage, exit=self.process.returncode, status="absent", released=True)
            return
        if self.reject_scan:
            check(self.process.returncode != 0 and self.result.read_text().startswith("status=FAIL\n"), "桩未拒绝错误预期")
            check("扫描结果与预期不符 reuse" in (run / "main.log").read_text(), "失败原因不符")
            check("E2E 场景 smoke 失败" in log, "编排未识别失败结果")
            save(negative=stage, exit=self.process.returncode, status="FAIL", released=True)
            return
        check(self.process.returncode == 0 and self.result.is_file(), f"启动失败，见 {self.log.name}")
        result = dict(line.split("=", 1) for line in self.result.read_text().splitlines())
        check(result["status"] == "PASS" and result["message"].endswith(self.scan), "桩未通过")
        check((run / "plugins/SeedProbe/private").read_text() == self.owner, "插件数据错误")
        check(not any(
            p.is_file() for t in TREES for p in (run / t).rglob("*")
        ), "运行库未释放")
        scope = (run / ".mc-testkit-runtime").read_text().removeprefix("stored:")
        index, = (self.project / ".gradle/mc-testkit/server-base/main").glob(f"*-{scope}.index")
        entries = read_index(index)
        if not scan_hash:
            scan_hash = entries[SCAN]
        check(entries[SCAN] == scan_hash, "扫描输出漂移")
        save(arm=self.project.parent.name, platform=self.platform, version=self.version, stage=stage,
             consumer=self.project.name, source=self.expected, files=self.count, restored=self.restored,
             overwritten=overwritten, copied=self.restored + overwritten, prepare_ms=self.prepare, ready_ms=int(result["ready"]) - int((run / "exec.ms").read_text()),
             scan=scan_hash, result=result["message"], exit=self.process.returncode, released=True)


def isolate(jobs):
    first, other = jobs
    path, digest = next(iter(declared(first.jar).items()))
    private = first.run / path
    reader = other.run / path
    blob = STORE / "objects" / digest[:2] / digest
    check(not private.samefile(reader), "运行库硬链接")
    with private.open("r+b") as target:
        byte = target.read(1)
        target.seek(0)
        target.write(bytes([byte[0] ^ 1]))
        target.flush()
        check(sha(private) != digest and sha(blob) == sha(reader) == digest, "原地修改穿透")
        target.seek(0)
        target.write(byte)
    check(sha(private) == digest, "还原失败")


def stop_owned(job):
    # 失败路径只收尾确属临时目录的服务端和对应客户端。
    # 另一个并发任务可能先准备失败，此时当前任务的 staged() 还没有机会读取 PID。
    pid = job.pid
    if pid is None:
        try:
            pid = int((job.run / "probe.pid").read_text())
        except (FileNotFoundError, ValueError):
            pass
    if pid and pid > 1 and Path(f"/proc/{pid}/cwd").resolve() == job.run.resolve():
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    if job.process.poll() is None:
        job.process.terminate()
        job.process.wait(timeout=30)


def scenario(base, kit, flavor, jar, stage, consumers, version="1.20.1"):
    interrupted = stage == "interrupt"
    before = {f: sha(f) for f in base.rglob("*.index")} if interrupted else {}
    jobs = []
    peak = run_peak = 0
    try:
        for offset, (name, expected) in enumerate(consumers.items()):
            jobs.append(Launch(base / name, kit, flavor, jar, PORT + offset, expected, version, stage))
        deadline = time.monotonic() + 720
        while not all(j.staged() for j in jobs):
            check(time.monotonic() < deadline, "准备超时")
            time.sleep(0.1)
        for j in jobs:
            j.inspect()
        if len(jobs) > 1 and base.name == "seed":
            isolate(jobs)
        if interrupted:
            job, = jobs
            (job.run / "go").touch()
            proc = Path(f"/proc/{job.pid}")
            while (proc / "exe").resolve().name != "java":
                check(job.process.poll() is None and time.monotonic() < deadline, "服务端没有进入 JVM")
                time.sleep(0.01)
            check((proc / "cwd").resolve() == job.run.resolve(), "进程目录不符")
            os.kill(job.pid, signal.SIGSTOP)
            path = job.run / next(iter(declared(jar)))
            path.unlink()
            path.with_suffix(".sha1").write_text("orphan")
            os.kill(job.pid, signal.SIGKILL)
        else:
            for j in jobs:
                (j.run / "go").touch()
        while any(j.process.poll() is None for j in jobs):
            check(time.monotonic() < deadline, "启动超时")
            peak = max(peak, sum(runtime(j.run) for j in jobs))
            run_peak = max(run_peak, sum(blocks(j.run) for j in jobs))
            time.sleep(0.2)
        for j in jobs:
            j.finish(stage, interrupted)
    finally:
        for j in jobs:
            stop_owned(j)
    if interrupted:
        check(before == {f: sha(f) for f in base.rglob("*.index")}, "短清单覆盖")
    runs = [p / "build/mc-testkit" for p in base.iterdir()]
    save(arm=base.name, platform=flavor, stage=stage, peak=peak, run_peak=run_peak,
         private_left=sum(runtime(p / "run-main") for p in runs),
         runs_left=sum(blocks(p / "run-main") for p in runs),
         interrupted_left=sum(blocks(d) for p in runs for d in p.glob("interrupted-*")),
         indexes=sum(blocks(p / ".gradle/mc-testkit/server-base") for p in base.iterdir()),
         seeds=len(list((STORE / "seeds").glob("*.index"))), **objects())


def matrix(arm, kit):
    base = DATA / arm
    add_projects(base)
    seed = arm == "seed"
    fresh = "seed" if seed else "cold"
    for flavor in ("paper", "folia"):
        jar = Path(os.environ[flavor.upper() + "_JAR"])
        save(arm=arm, platform=flavor, launcher=sha(jar), kit=sha(kit))
        scenario(base, kit, flavor, jar, "first", {"alpha": "cold"})
        scenario(base, kit, flavor, jar, "restart", {"alpha": "project"})
        scenario(base, kit, flavor, jar, "new", {"beta": fresh})
        scenario(base, kit, flavor, jar, "parallel", {"one": fresh, "two": fresh})
    if seed:
        negative_controls(base, kit)


def negative_controls(base, kit):
    jar = DATA / "renamed.jar"
    shutil.copy2(os.environ["PAPER_JAR"], jar)

    def run(stage, expected="project"):
        scenario(base, kit, "paper", jar, stage, {"alpha": expected})

    run("renamed")
    # 只改 ZIP 的元数据，保留有效启动包、原名、原长度与 mtime。
    original = jar.stat()
    with jar.open("r+b") as out:
        out.seek(10)
        tick = out.read(1)
        out.seek(10)
        out.write(bytes([tick[0] ^ 2]))
    os.utime(jar, ns=(original.st_atime_ns, original.st_mtime_ns))
    check(jar.stat().st_size == original.st_size and jar.stat().st_mtime_ns == original.st_mtime_ns, "换包元数据变化")
    save(replacement=sha(jar))
    run("replacement", "cold")
    shutil.copy2(os.environ["PAPER_JAR"], jar)
    stale = base / "alpha/server" / SCAN
    stale.parent.mkdir(parents=True)
    stale.write_text("stale")
    run("template", "seed")
    stale.unlink()
    run("interrupt")
    run("retry")
    recovery, = (base / "alpha/build/mc-testkit").glob("interrupted-main-*")
    check(any(p.read_text() == "orphan" for p in recovery.rglob("*.sha1")), "中断残留未隔离")
    digest = next(iter(declared(jar).values()))
    blob = STORE / "objects" / digest[:2] / digest
    blob.unlink()
    run("missing", "cold")
    check(sha(blob) == digest, "缺项未重建")
    run("repaired")
    newer = Path(os.environ["PAPER21"])
    save(version="1.21.1", launcher=sha(newer))
    scenario(base, kit, "paper", newer, "version", {"alpha": "cold"}, "1.21.1")
    run("switchback")
    # 对已有项目故意要求重建扫描，必须得到桩失败和任务非零退出，恢复正确预期后再次通过。
    run("reject")
    run("recover")


def main():
    ROOT.mkdir()
    scratch = Path(tempfile.mkdtemp(dir=os.getenv("SEED_BULK", ROOT), prefix="runtime-"))
    DATA.symlink_to(scratch)
    HOME.mkdir()
    (DATA / "caches").mkdir()
    (HOME / "caches").symlink_to(DATA / "caches")
    wrapper(17, os.environ["JAVA_HOME"])
    wrapper(21, os.environ["JAVA21_HOME"])
    for game, name in [("1.20.1", "VANILLA"), ("1.21.1", "VANILLA21")]:
        loom = HOME / "caches/fabric-loom" / game
        loom.mkdir(parents=True)
        shutil.copy(os.environ[name], loom / "minecraft-server.jar")
    old = Path(os.environ["CONTROL_JAR"])
    new = Path(os.environ["CANDIDATE_JAR"])
    check(sha(old) != sha(new), "对照构件相同")
    try:
        matrix("control", old)
        STORE.rename(DATA / "control-store")
        matrix("seed", new)
    finally:
        subprocess.run([GRADLE, "-g", HOME, "--stop"], check=True)


scan_hash = None
if __name__ == "__main__":
    main()
