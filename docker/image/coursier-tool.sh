#!/usr/bin/env bash
set -euo pipefail
source /usr/local/libexec/coursier-env.sh || exit 1
name="${0##*/}"
case "$name" in
  cs) executable=/usr/share/coursier/cs ;;
  scala|scala-cli)
    executable=/usr/share/coursier/bin/scala-cli
    # Match build.sbt unless the caller supplies a default; directives and --scala still take precedence.
    use_default=true
    for argument in "$@"; do
      case "$argument" in
        --) break ;;
        --cli-default-scala-version|--cli-default-scala-version=*) use_default=false; break ;;
      esac
    done
    if "$use_default"; then
      set -- --cli-default-scala-version 3.10.1 "$@"
    fi
    ;;
  metals|bloop) executable="/usr/share/coursier/bin/$name" ;;
  sbt) executable=/opt/sbt/bin/sbt ;;
  *) printf 'Invoke this launcher as cs, scala, metals, bloop, scala-cli or sbt.\n' >&2; exit 2 ;;
esac
exec "$executable" "$@"
