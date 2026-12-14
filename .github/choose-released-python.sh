#!/bin/sh

# Configures the tests to run against the appose-python release that
# builders would install for a release of this version of appose-java (see
# ApposeRequirement): e.g., appose>=1.1,<1.2 for 1.1.3-SNAPSHOT. If PyPI has
# no such release yet, as after a bump to a new minor version, skips the build.
#
# Usage: .github/choose-released-python.sh

set -e

version=$(mvn -B -q help:evaluate -Dexpression=project.version -DforceStdout)
version=${version%%-*}
major=${version%%.*}
minor=${version#*.}
minor=${minor%%.*}
requirement="appose>=$major.$minor,<$major.$((minor + 1))"

# Note: Only the build with the latest appose-python should deploy.
echo "NO_DEPLOY=1" >> "$GITHUB_ENV"

if curl -fsS https://pypi.org/simple/appose/ | grep -q "appose-$major\.$minor\.[0-9]"
then
  echo "==> Testing against $requirement"
  echo "APPOSE_PYTHON_REQUIREMENT=$requirement" >> "$GITHUB_ENV"
else
  echo "::notice::No appose-python release matches $requirement yet; skipping the build."
  echo "SKIP_BUILD=1" >> "$GITHUB_ENV"
fi
