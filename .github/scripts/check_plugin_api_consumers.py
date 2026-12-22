#!/usr/bin/env python3
"""Run the plugin API fixtures against an isolated Maven Local publication."""

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile


def main():
    oss = Path(__file__).resolve().parents[2]
    repository = Path(sys.argv[1]).resolve()
    catalog = (oss / "gradle/libs.versions.toml").read_text()
    versions = {key: re.search(rf'^{key}\s*=\s*"([^\"]+)"', catalog, re.MULTILINE)[1]
                for key in ("kotlin", "ksp")}
    properties = "\n".join([
        "viaductFixturePublished=true",
        "viaductVersion=" + (oss / "VERSION").read_text().strip(),
        "kotlinVersion=" + versions["kotlin"],
        "kspVersion=" + versions["ksp"],
        "org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=768m",
    ]) + "\n"
    directory = Path(tempfile.mkdtemp(prefix="viaduct-plugin-api-"))
    print(f"Published plugin API fixtures and logs: {directory}", flush=True)
    wrapper = oss / ".copybara/public/gradlew"
    if not wrapper.exists():
        wrapper = oss / "gradlew"

    def run(work, phase, *arguments, diagnostic=None):
        log = directory / f"{work.name}-{phase}.log"
        print(f"{work.name}: {phase}; log: {log}", flush=True)
        with log.open("w") as stream:
            result = subprocess.run([
                str(work / "gradlew"), "--max-workers=4", "--console=plain",
                "--configuration-cache", "--configuration-cache-problems=fail",
                "-Dorg.gradle.unsafe.isolated-projects=true", "-Pksp.project.isolation.enabled=true",
                "-Dmaven.repo.local=" + str(repository), *sys.argv[2:], *arguments,
            ], cwd=work, env=dict(os.environ, USE_MAVEN_LOCAL="true"), stdout=stream, stderr=subprocess.STDOUT)
        output = log.read_text()
        if (result.returncode != 0) != (diagnostic is not None) or (diagnostic and diagnostic not in output):
            raise RuntimeError(f"Plugin API fixture {phase} failed:\n{output}")

    for name in ("independent-api", "persistence"):
        work = directory / name
        shutil.copytree(oss / "gradle-plugins/gradletestapps" / name, work,
                        ignore=shutil.ignore_patterns("build", ".gradle", ".kotlin"))
        shutil.copy2(oss / "gradle/libs.versions.toml", work / "libs.versions.toml")
        shutil.copy2(wrapper, work / "gradlew")
        shutil.copytree(oss / "gradle/wrapper", work / "gradle/wrapper")
        (work / "gradle.properties").write_text(properties)
        if name == "persistence":
            (work / "fixture-plugin/gradle.properties").write_text(properties)
        run(work, "check", "check")
        if name == "independent-api":
            for property_name, value, diagnostic in (
                ("fixtureManifestOwner", "another-module", "but its owner is 'independent'"),
                ("fixtureManifestApi", "kotlin", "but producer 'dev.example.greeting_api' requires"),
                ("fixtureResolverField", "missing", "no defining schema contribution"),
            ):
                run(work, property_name, "generateViaductExecutionRegistryResourceIndex",
                    f"-P{property_name}={value}", diagnostic=diagnostic)
        else:
            invalid_schema = "\ntype DisallowedFixtureType { id: ID }\n"
            catalog = work / "app/catalog/src/catalog/viaduct/catalog.graphqls"
            original = catalog.read_text()
            catalog.write_text(original + invalid_schema)
            run(work, "invalid-central-schema", ":app:assembleViaductCentralSchema", diagnostic="PERSISTENCE_FIXTURE_RULE")
            catalog.write_text(original)
            addition = work / "application-only/src/finalSchema/rejected.graphqls"
            addition.parent.mkdir(parents=True)
            addition.write_text(invalid_schema)
            run(work, "invalid-final-schema", ":application-only:assembleViaductFinalSchema", diagnostic="PERSISTENCE_FIXTURE_RULE")
    shutil.rmtree(directory)
    print("Published plugin API checks passed", flush=True)


if __name__ == "__main__":
    main()
