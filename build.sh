#!/usr/bin/env sh
set -eu

project_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
maven=${MAVEN_CMD:-mvn}
nuvotifier_version=2.7.3
expected_sha256=5fe5457e9ba7989dc9446f522a690e4e877236ba2fc5e90ed66fad33d3c69f39

temporary_dir=$(mktemp -d "${TMPDIR:-/tmp}/mineage-voterewards-build.XXXXXX")
nuvotifier_jar=$temporary_dir/nuvotifier.jar
cleanup() {
    if [ -f "$nuvotifier_jar" ]; then
        unlink "$nuvotifier_jar"
    fi
    rmdir "$temporary_dir"
}
trap cleanup EXIT

if [ -n "${NUVOTIFIER_JAR:-}" ]; then
    cp -- "$NUVOTIFIER_JAR" "$nuvotifier_jar"
else
    curl --fail --silent --show-error --location --retry 2 --proto '=https' --proto-redir '=https' \
        "https://github.com/NuVotifier/NuVotifier/releases/download/v$nuvotifier_version/nuvotifier.jar" \
        --output "$nuvotifier_jar"
fi

if command -v sha256sum >/dev/null 2>&1; then
    checksum=$(sha256sum < "$nuvotifier_jar")
else
    checksum=$(shasum -a 256 < "$nuvotifier_jar")
fi
if [ "${checksum%% *}" != "$expected_sha256" ]; then
    printf 'Expected an official NuVotifier %s release JAR. SHA-256 verification failed.\n' \
        "$nuvotifier_version" >&2
    exit 1
fi

# The upstream release JAR contains the Bukkit API and is provided by the server.
"$maven" -f "$project_dir/pom.xml" -N "$@" org.apache.maven.plugins:maven-install-plugin:3.1.2:install-file \
    "-Dfile=$nuvotifier_jar" -DgroupId=com.vexsoftware -DartifactId=nuvotifier \
    "-Dversion=$nuvotifier_version" -Dpackaging=jar -DgeneratePom=true
"$maven" -f "$project_dir/pom.xml" "$@" clean package
