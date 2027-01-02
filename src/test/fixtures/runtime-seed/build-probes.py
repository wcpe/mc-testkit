"""用 Gradle 自带 Kotlin 编译器和调用方提供的本地依赖构建两枚测试插件。"""

import os
import subprocess
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED

here = Path(__file__).resolve().parent
out = Path(os.environ["PROBE_DIR"])
out.mkdir(parents=True, exist_ok=True)
lib = Path(os.environ["GRADLE_HOME"]) / "lib"
stdlib, = lib.glob("kotlin-stdlib-*.jar")
reflex = os.environ["REFLEX_CP"].split(os.pathsep)
classes = out / "compiled.jar"
subprocess.run([
    "java", "-XX:ActiveProcessorCount=2", "-cp", str(lib / "*"),
    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-jvm-target", "17",
    "-no-stdlib", "-no-reflect", "-classpath",
    os.pathsep.join([str(stdlib), *reflex, os.environ["PAPER_API_CP"]]),
    "-d", classes, here / "SeedProbe.kt",
], check=True)

for name in ("SeedPeer", "SeedProbe"):
    with ZipFile(out / (name + ".jar"), "w", ZIP_DEFLATED) as jar:
        depends = "depend: [SeedPeer]\n" if name == "SeedProbe" else ""
        jar.writestr("plugin.yml", f"name: {name}\nmain: fixture.{name}\nversion: '1'\n"
                                  f"api-version: '1.20'\nfolia-supported: true\n{depends}")
        with ZipFile(classes) as compiled:
            for item in compiled.namelist():
                if item.startswith("fixture/" + name):
                    jar.writestr(item, compiled.read(item))
        if name == "SeedProbe":
            for dep in (stdlib, *reflex):
                with ZipFile(dep) as source:
                    for item in source.namelist():
                        if item.endswith(".class") and not item.startswith("META-INF/") and item != "module-info.class":
                            jar.writestr(item, source.read(item))
