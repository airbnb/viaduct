#!/usr/bin/env python3
"""Check isolated-project rebuilds of the published Kotlin and Java demoapps."""

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile


EDITS = {
    "jetty-starter": (
        "Hello from Jetty + Viaduct!", "Hello from rebuilt Jetty + Viaduct!", ":resolvers:compileKotlin", "generateViaductGRTClassFiles",
        [
            "resolvers/src/main/kotlin/com/example/viadapp/resolvers/HelloWorldResolvers.kt",
            "src/test/kotlin/com/example/viadapp/resolvers/HelloWorldTest.kt",
        ],
    ),
    "starwars-java": (
        "basic info only", "updated profile", ":modules:filmography:compileJava", "generateViaductJavaGRTSources",
        [
            "modules/filmography/src/main/java/com/example/starwars/modules/filmography/characters/resolvers/ProfileFieldResolver.java",
            "modules/filmography/src/test/java/com/example/starwars/modules/filmography/CharacterResolverUnitTests.java",
            "src/test/java/com/example/starwars/service/StarWarsJavaIntegrationTest.java",
        ],
    ),
}


def main():
    source = Path(sys.argv[1]).resolve()
    repository = Path(sys.argv[2]).resolve()
    environment = dict(os.environ, USE_MAVEN_LOCAL="true")
    arguments = ["-Dmaven.repo.local=" + str(repository), "--console=plain", *sys.argv[3:]]
    output = source / "build"
    output.mkdir(exist_ok=True)
    directory = Path(tempfile.mkdtemp(prefix="rebuild-check-", dir=output))
    work = directory / source.name
    shutil.copytree(source, work, ignore=shutil.ignore_patterns("build", ".gradle", ".kotlin"))
    arguments += ["--configuration-cache", "--configuration-cache-problems=fail", "--no-build-cache",
                  "-Dorg.gradle.unsafe.isolated-projects=true", "-Pksp.project.isolation.enabled=true"]
    old, new, compiler, generator, files = EDITS[source.name]

    def run(phase):
        log = directory / (phase + ".log")
        print(f"{source.name}: {phase}; log: {log}", flush=True)
        with log.open("w") as stream:
            result = subprocess.run([str(work / "gradlew"), "test", *arguments], cwd=work, env=environment,
                                    stdout=stream, stderr=subprocess.STDOUT)
        text = log.read_text()
        if result.returncode:
            raise RuntimeError(f"Demoapp {phase} failed:\n{text}")
        return text

    def reused(text, allow_agent_filter=False):
        configuration_reused = "Reusing configuration cache." in text
        if not (configuration_reused or (allow_agent_filter and re.search(
            r"^Calculating task graph as configuration cache cannot be reused because the file system entry "
            r"'[^'\r\n]*/agent-config/access-filter\.json' has been created\.$", text, re.MULTILINE
        ))):
            raise AssertionError(text)
        for task in ("assembleViaductCentralSchema", generator):
            if not re.search(rf"^> Task :{task} UP-TO-DATE$", text, re.MULTILINE):
                raise AssertionError(text)
        return configuration_reused

    run("initial")
    if not reused(run("unchanged"), allow_agent_filter=source.name == "starwars-java"):
        reused(run("after-agent-config"))
    for relative in files:
        path = work / relative
        text = path.read_text()
        if old not in text:
            raise AssertionError(f"Missing edit target: {path}")
        path.write_text(text.replace(old, new))
    changed = run("body-edit")
    reused(changed)
    if not re.search(rf"^> Task {re.escape(compiler)}$", changed, re.MULTILINE):
        raise AssertionError(changed)
    print(f"{source.name}: rebuild checks passed", flush=True)
    shutil.rmtree(directory)


if __name__ == "__main__":
    main()
