import json
import os
import shutil
import socket
import subprocess
import time
from pathlib import Path

work = Path(os.environ["ACTION_E2E_ROOT"])
root = Path(os.environ.get("MC_TESTKIT_REAL_SERVER_ROOT", ""))
mcbot = Path(os.environ["ACTION_E2E_MCBOT"])

def check(flavor, server_jar, api_dir, probe, java_home, protocol):
    run_dir = work / f"{flavor}-run"
    (run_dir / "plugins").mkdir(parents=True, exist_ok=True)
    shutil.copyfile(server_jar.parent / "eula.txt", run_dir / "eula.txt")
    shutil.copyfile(probe, run_dir / "plugins" / "action-probe.jar")
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    (run_dir / "server.properties").write_text(
        f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\n"
        "enforce-secure-profile=false\nview-distance=4\nsimulation-distance=4\n"
        "level-type=minecraft:flat\n",
        encoding="ascii",
    )
    libraries = sorted(api_dir.glob("*.jar"))
    java = Path(java_home) / "bin" / "java.exe"
    classpath = ";".join([str(server_jar), *(str(item) for item in libraries)])
    env = {
        key: value
        for key, value in os.environ.items()
        if not key.startswith(("MC_TESTKIT_", "MCBOT_", "MCPROTO_", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS"))
    }
    env["PATH"] = str(java.parent) + ";" + os.environ["SystemRoot"] + r"\System32;" + os.environ["SystemRoot"]
    for executable in ("node", "npm", "npx", "go"):
        assert shutil.which(executable, path=env["PATH"]) is None
    server_env = dict(
        env,
        MC_TESTKIT_E2E_SCENARIO="mcbot-actions",
        MC_TESTKIT_E2E_RESULT_FILE=str(run_dir / "result.properties"),
        JAVA_HOME=str(java.parent.parent),
    )
    log = (run_dir / "server.log").open("wb")
    server = subprocess.Popen(
        [
            str(java), "-Xms256m", "-Xmx1200m", "-XX:ActiveProcessorCount=2",
            "-Dterminal.jline=false", "-Dterminal.ansi=false", "-Dfile.encoding=UTF-8",
            "-cp", classpath, "org.bukkit.craftbukkit.Main", "nogui",
        ],
        cwd=run_dir, stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT, env=server_env,
    )
    bot = None
    try:
        deadline = time.time() + 150
        while time.time() < deadline:
            if server.poll() is not None:
                raise RuntimeError(f"{flavor} 服务端提前退出")
            if "Done (" in (run_dir / "server.log").read_text(encoding="utf-8", errors="replace"):
                break
            time.sleep(0.5)
        else:
            raise RuntimeError(f"{flavor} 服务端未就绪")
        bot = subprocess.Popen(
            [str(mcbot), "-ipc"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, text=True, bufsize=1, env=env,
        )
        def send(frame):
            bot.stdin.write(json.dumps(frame, separators=(",", ":")) + "\n")
            bot.stdin.flush()
        def receive():
            line = bot.stdout.readline()
            if not line:
                raise RuntimeError("mcbot 标准输出提前结束")
            return json.loads(line)
        assert receive()["event"] == "ready"
        send({"cmd": "negotiate", "ipc_versions": [1], "request_id": "negotiate"})
        assert receive()["event"] == "negotiated"
        send({
            "cmd": "capabilities", "game_protocol": protocol,
            "required_actions": ["chat", "look", "move_to"], "request_id": "offline",
        })
        while receive().get("request_id") != "offline":
            pass
        send({
            "cmd": "spawn", "id": "action", "username": "ActionBot",
            "addr": f"127.0.0.1:{port}", "game_protocol": protocol,
            "lifecycle_events": True, "request_id": "spawn",
        })
        while receive().get("event") != "spawned":
            pass
        send({
            "cmd": "wait_message", "id": "action", "generation": 1,
            "request_id": "ready", "text": "E2E_READY:mcbot-actions",
            "message_kind": "system", "literal_only": True, "timeout_ms": 10000,
        })
        while receive().get("request_id") != "ready":
            pass
        send({
            "cmd": "wait_message", "id": "action", "generation": 1,
            "request_id": "start", "contains": "ACTION_START:",
            "message_kind": "system", "literal_only": True, "timeout_ms": 10000,
        })
        start_text = None
        while start_text is None:
            event = receive()
            if event.get("request_id") == "start" and event.get("status") == "completed":
                start_text = event["message"]["text"]
        x, y, z = (float(value) for value in start_text.split(":", 1)[1].split(","))
        def action(name, fields):
            send(dict({"cmd": name, "id": "action", "request_id": name}, **fields))
            assert receive().get("status") == "accepted"
            assert receive().get("status") == "completed"
        action("move_to", {"x": x + 2.0, "y": y, "z": z, "radius": 0.6})
        action("chat", {"message": "hello-actions"})
        action("look", {"yaw": 90.0, "pitch": -15.0})
        time.sleep(0.8)
        send({"cmd": "disconnect", "id": "action", "request_id": "disconnect"})
        while receive().get("event") != "disconnected":
            pass
        send({"cmd": "quit", "request_id": "quit"})
        while receive().get("event") != "exiting":
            pass
        assert bot.wait(8) == 0
        assert server.wait(60) == 0
        result = dict(
            line.split("=", 1)
            for line in (run_dir / "result.properties").read_text(encoding="ascii").splitlines()
            if "=" in line
        )
        assert result["status"] == "PASS", result
        print(f"{flavor} {result.get('game')} PASS chat=true look=true moveTo=true", flush=True)
    finally:
        if bot is not None and bot.poll() is None:
            bot.kill()
            bot.wait()
        if server.poll() is None:
            try:
                server.stdin.write(b"stop\n")
                server.stdin.flush()
                server.wait(25)
            except Exception:
                server.kill()
                server.wait(10)
        log.close()
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", port))
        print(f"{flavor} 端口已释放", flush=True)

for args in (
    ("folia", Path(os.environ["ACTION_E2E_FOLIA_JAR"]), Path(os.environ["ACTION_E2E_FOLIA_API"]),
     Path(os.environ["ACTION_E2E_FOLIA_PROBE"]), os.environ["MC_TESTKIT_JAVA_HOME_17"], 763),
    ("paper", Path(os.environ["ACTION_E2E_PAPER_JAR"]), Path(os.environ["ACTION_E2E_PAPER_API"]),
     Path(os.environ["ACTION_E2E_PAPER_PROBE"]), os.environ["MC_TESTKIT_JAVA_HOME_21"], 767),
):
    check(*args)
