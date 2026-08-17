#!/usr/bin/env bash

set -euo pipefail

forbidden_pattern='\.svc\.cluster\.local|/(Users|home)/[^/]+/\.config/'

if git grep -nE "${forbidden_pattern}" -- . ':!scripts/check-public-tree.sh'; then
  printf 'error: tracked files contain private release metadata\n' >&2
  exit 1
fi

if git grep -nF 'name: Test User' -- .; then
  printf 'error: tracked fixtures contain personal profile data\n' >&2
  exit 1
fi

printf 'tracked public-release metadata check passed\n'
