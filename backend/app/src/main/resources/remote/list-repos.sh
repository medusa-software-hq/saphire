# Lists the directories of ~/work/repos, one line each, with tab-separated fields:
#   repo  <name> <bare> <branch> <commit> <commit time> <branches> <KiB of objects> <FETCH_HEAD time>
#   other <name>
# `other` is a directory that isn't a Git repository of its own. Every field after a repository's
# name may be empty: no branch when HEAD is detached, no commit before the first one, no FETCH_HEAD
# time if nothing was ever fetched into it. Times are seconds since the epoch. Git refuses tabs and
# newlines in branch names, so they're printed as they are.
cd ~/work/repos 2>/dev/null || exit 0
for dir in */; do
  [ -d "$dir" ] || continue
  repo=${dir%/}
  top=$(cd "$repo" && pwd -P)
  git=$(git -C "$repo" rev-parse --absolute-git-dir 2>/dev/null)
  # A directory inside another repository isn't one of its own
  if [ "$git" != "$top" ] && [ "$git" != "$top/.git" ]; then
    printf 'other\t%s\n' "$repo"
    continue
  fi
  bare=$(git -C "$repo" rev-parse --is-bare-repository)
  branch=$(git -C "$repo" symbolic-ref -q --short HEAD)
  commit=$(git -C "$repo" log -1 --format=%h 2>/dev/null)
  committed=$(git -C "$repo" log -1 --format=%ct 2>/dev/null)
  branches=$(git -C "$repo" for-each-ref --format=x refs/heads | wc -l)
  kib=$(git -C "$repo" count-objects -v | awk '/^size(-pack)?:/ { kib += $2 } END { print kib + 0 }')
  fetched=$(date -r "$git/FETCH_HEAD" +%s 2>/dev/null)
  printf 'repo\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$repo" "$bare" "$branch" "$commit" "$committed" "$branches" "$kib" "$fetched"
done
