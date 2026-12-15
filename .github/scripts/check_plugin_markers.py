#!/usr/bin/env python3
"""Check the supported installation markers in a fresh Maven publication."""

from pathlib import Path
import sys


repository = Path(sys.argv[1])
version = sys.argv[2]
required = ("settings-gradle-plugin", "kotlinapi", "javaapi",
            "module-kotlin-gradle-plugin", "module-java-gradle-plugin")
retired = ("application-gradle-plugin", "metamodule-gradle-plugin", "module-gradle-plugin")
for name in required + retired:
    plugin = "com.airbnb.viaduct." + name
    artifact = plugin + ".gradle.plugin"
    pom = repository / plugin.replace(".", "/") / artifact / version / f"{artifact}-{version}.pom"
    if pom.is_file() != (name in required):
        raise AssertionError(f"Unexpected publication marker: {pom}")
