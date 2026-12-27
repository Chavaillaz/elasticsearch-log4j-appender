# Same as -> export newVersion=x.x.x
# Stops at the first command failing, rather than tagging a version that could not be set
set -eu

# The release commit is undone at the end, which would discard any uncommitted change along with it
if ! git diff --quiet || ! git diff --cached --quiet; then
    echo "Commit or stash the changes first" >&2
    exit 1
fi

# The release is made of what GitHub has and its workflows check: neither of a branch still being written, nor of a
# master missing what was merged there. Not fetched quietly, as git would then stop at a tag that differs from the one
# on GitHub without naming it
git fetch --tags origin
branch=$(git symbolic-ref --quiet --short HEAD) || branch="a detached commit"
case "${branch}" in
    master | [0-9]*.x) ;;
    *)
        echo "Check out master, or the branch of an earlier version (such as 2.2.x), instead of ${branch}" >&2
        exit 1
        ;;
esac
if [ "$(git rev-parse HEAD)" != "$(git rev-parse "origin/${branch}")" ]; then
    echo "${branch} differs from the one on GitHub, pull or push first" >&2
    exit 1
fi

# The version the branch builds is the <version> right under <project>, the only one indented once
currentVersion=$(sed -n 's:^    <version>\(.*\)</version>$:\1:p' pom.xml)
expectedVersion=${currentVersion%-SNAPSHOT}
echo "Enter version number (x.x.x) [${expectedVersion}]: "
read -r newVersion
newVersion=${newVersion:-${expectedVersion}}
if ! printf '%s\n' "${newVersion}" | grep -Eq '^(0|[1-9][0-9]*)(\.(0|[1-9][0-9]*)){2}$'; then
    echo "Invalid version number: ${newVersion}" >&2
    exit 1
fi
if git show-ref --quiet --verify "refs/tags/${newVersion}"; then
    echo "${newVersion} is tagged already, here or on GitHub" >&2
    exit 1
fi
# Maven Central keeps a release for ever, so that any other version than the one the branch builds is entered twice
if [ "${newVersion}" != "${expectedVersion}" ]; then
    echo "${branch} builds ${currentVersion}, enter ${newVersion} again to release it all the same: "
    read -r confirmedVersion
    if [ "${confirmedVersion}" != "${newVersion}" ]; then
        echo "${newVersion} is not released" >&2
        exit 1
    fi
fi

# Whatever stops the script before the tag is pushed leaves the branch, its files and the tags as they were
start=$(git rev-parse HEAD)
undo() {
    trap "" HUP INT QUIT TERM
    # git does not let a second Ctrl+C be ignored, nor the window being closed: it runs where neither reaches it, in a
    # process group of its own
    git() { perl -e 'setpgrp; exec @ARGV' git "$@"; }
    git tag --delete "${newVersion}" > /dev/null 2>&1 || true
    git reset --quiet "${start}"
    git checkout --quiet pom.xml
    echo "The release of ${newVersion} is undone here, ${branch} is as it was" >&2
}
trap undo EXIT
# Not every shell runs the above when it is interrupted, unless it is told to exit
trap "exit 1" HUP INT QUIT TERM

export GPG_TTY=$(tty)
mvn versions:set -DnewVersion="${newVersion}" -DgenerateBackupPoms=false
# mvn clean deploy -Prelease -> Done by Github actions
# Only the version change goes in the release, not whatever else lies untracked in the working tree
git add pom.xml
git commit -m "Release ${newVersion}"
git tag "${newVersion}"
git reset HEAD~1
git checkout pom.xml
# Master moves to the next minor version, Maven sorting the snapshot of a version before its release, and the branch
# of an earlier version to the next patch, the next minor being the one of master. A later version is kept: the one
# master builds already after a patch release, or while preparing the next major
nextVersion=$(awk -v branch="${branch}" -v released="${newVersion}" -v current="${currentVersion}" 'BEGIN {
    split(released, n, "."); split(current, c, "[.-]")
    if (branch == "master") { n[2]++; n[3] = 0 } else n[3]++
    # Compared up to the first number that differs
    for (i = 1; i < 3 && c[i] + 0 == n[i] + 0; i++);
    if (c[i] + 0 < n[i] + 0) printf "%d.%d.%d-SNAPSHOT", n[1], n[2], n[3]
}')
if [ -n "${nextVersion}" ]; then
    mvn versions:set -DnewVersion="${nextVersion}" -DgenerateBackupPoms=false
    git commit -m "Raise the snapshot past release ${newVersion}" pom.xml
fi
# Last, so that nothing is left to fail once GitHub has the tag. After a push cut short, the next run tells whether it
# has: the version is then refused, as tagged already
git push origin "${newVersion}"
trap - EXIT
