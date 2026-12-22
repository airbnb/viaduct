plugins { base }

tasks.check {
    dependsOn("${project.path.trimEnd(':')}:app:check", "${project.path.trimEnd(':')}:application-only:check")
}
