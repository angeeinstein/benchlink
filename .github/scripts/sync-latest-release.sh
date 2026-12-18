#!/usr/bin/env bash
# Makes the moving release LATEST (e.g. android-latest) hold exactly the files of the versioned
# release VERSION_TAG (e.g. android-v0.1.163) and moves its tag to that release's commit.
# Safe to run again and again: when the files already match (by SHA-256) and the tag is in place it
# changes nothing, and it repairs a run that stopped half-way. Files named in LAST_FILES are uploaded
# after the others (the app's release information, so it never names an APK that is not there yet).
#
#   sync-latest-release.sh LATEST VERSION_TAG TITLE NOTES [LAST_FILES]
set -euo pipefail
latest=$1 version_tag=$2 title=$3 notes=$4 last=${5:-}
repo=${GITHUB_REPOSITORY:?}

digests() { gh api "repos/$repo/releases/tags/$1" --jq '.assets[] | "\(.name) \(.digest)"' 2>/dev/null | sort || true; }

commit=$(git rev-list -n1 "$version_tag")
want=$(digests "$version_tag")
have=$(digests "$latest")
if [ -z "$want" ]; then echo "::error::$version_tag has no files"; exit 1; fi
if [ "$want" = "$have" ] && [ "$(git rev-list -n1 "$latest" 2>/dev/null || true)" = "$commit" ]; then
  echo "$latest already holds $version_tag"; exit 0
fi

dir=$(mktemp -d)
gh release download "$version_tag" -D "$dir"
git tag -f "$latest" "$commit"
git push -f origin "refs/tags/$latest"
if gh release view "$latest" > /dev/null 2>&1; then
  gh release edit "$latest" --notes "$notes"
else
  gh release create "$latest" --title "$title" --notes "$notes" --target "$commit"
fi
first=() final=()
for f in "$dir"/*; do
  if [[ " $last " == *" $(basename "$f") "* ]]; then final+=("$f"); else first+=("$f"); fi
done
gh release upload "$latest" "${first[@]}" --clobber
if [ ${#final[@]} -gt 0 ]; then gh release upload "$latest" "${final[@]}" --clobber; fi
# files the version does not have (any more)
for name in $(gh api "repos/$repo/releases/tags/$latest" --jq '.assets[].name'); do
  [ -e "$dir/$name" ] || gh release delete-asset "$latest" "$name" --yes
done
echo "$latest now holds $version_tag ($commit)"
