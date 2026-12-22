#!/usr/bin/env bash
# Vulnerability scan shared by CI (security-scan job) and CD (image job), so both gates apply the same rules.
#
# Usage:
#   scripts/ci/trivy-scan.sh fs              scan the repository's dependency manifests (pom.xml)
#   scripts/ci/trivy-scan.sh image IMAGE     scan a locally built image: OS packages and the application JAR
#
# Policy (identical for both modes):
#   --severity HIGH,CRITICAL  only these levels can fail the build
#   --ignore-unfixed          skip findings with no released fix, since nothing could be upgraded anyway
#   --exit-code 1             any remaining finding fails the step
#   .trivyignore              accepted findings, one CVE per line with a reason and an expiry date
#
# Trivy runs from its official image, pinned by digest, so no third-party GitHub Action has to be trusted and the
# scanner binary cannot change underneath us. To upgrade: docker buildx imagetools inspect aquasec/trivy:<version>
set -euo pipefail

# Git Bash on Windows rewrites arguments like `-w /src` into Windows paths; this turns that off. No effect on Linux.
export MSYS_NO_PATHCONV=1

TRIVY_IMAGE="aquasec/trivy:0.58.1@sha256:ab70a02200597efa04748f210f793936eb647cbcdb0ea69cc30b226d6f5a22c7"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
POLICY=(--severity HIGH,CRITICAL --ignore-unfixed --exit-code 1 --ignorefile /src/.trivyignore)

mode="${1:?usage: trivy-scan.sh fs | image IMAGE | sbom IMAGE OUTPUT_FILE}"
case "$mode" in
  fs)
    # Mount the repository read-only at /src and scan it as a filesystem.
    docker run --rm -v "$ROOT:/src:ro" -w /src "$TRIVY_IMAGE" \
      fs --scanners vuln "${POLICY[@]}" .
    ;;
  image)
    image="${2:?usage: trivy-scan.sh image IMAGE}"
    # The Docker socket lets Trivy read the image from the runner's local Docker daemon, so the image never has to
    # be pushed before it is scanned. The repository mount is only there so .trivyignore applies to images too.
    docker run --rm \
      -v /var/run/docker.sock:/var/run/docker.sock \
      -v "$ROOT:/src:ro" -w /src \
      "$TRIVY_IMAGE" image "${POLICY[@]}" "$image"
    ;;
  sbom)
    # Writes a CycloneDX SBOM of the image, for the signed SBOM attestation in cd.yml. It is not a gate.
    image="${2:?usage: trivy-scan.sh sbom IMAGE OUTPUT_FILE}"
    output="${3:?usage: trivy-scan.sh sbom IMAGE OUTPUT_FILE}"
    out_dir="$(cd "$(dirname "$output")" && pwd)"
    docker run --rm \
      -v /var/run/docker.sock:/var/run/docker.sock \
      -v "$out_dir:/out" \
      "$TRIVY_IMAGE" image --format cyclonedx --output "/out/$(basename "$output")" "$image"
    ;;
  *)
    echo "unknown mode: $mode (expected fs, image, or sbom)" >&2
    exit 2
    ;;
esac
