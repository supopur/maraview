#!/usr/bin/env bash
# Interactive release of MaraFlow, Maraview and the Duino-S firmware, from the version bump to the live
# update channel:
#   1. bumps the version (VERSION / plc_hal.h), commits, tags v<x.y.z> and pushes master + tag
#   2. builds what CI does not, from a clean checkout of the tag: macOS DMGs, the firmware image
#   3. waits for CI's Windows installer and Linux AppImage on the GitHub release and downloads them
#   4. signs every file into the channel (release.mjs add) and publishes it (deploy.sh)
#   5. reads the live manifest back
# A failed run can be started again: a version that is already tagged is finished, not bumped again.
#
#   cdn/updates/release-wizard.sh              interactive
#   DRY_RUN=1 cdn/updates/release-wizard.sh    checks and plan only: changes, pushes and publishes nothing
#
# Non-interactive (scripts, CI, AI agents): any --release turns every prompt off.
#   cdn/updates/release-wizard.sh --release fw=patch --notes fw="Oprava čtení DS18B20" --yes
#   --release P=V       release product P (flow, view, fw) as V: patch, minor, major, x.y.z, or resume
#                       (finish the version that is already tagged); repeat for more products
#   --notes P=TEXT      release notes for P, shown in the update offer
#   --notes-file P=F    the same, read from file F
#   --yes               go ahead; without it the run stops after the plan, as with DRY_RUN=1
#
# Repositories: this one (maraview), MARAFLOW_DIR (default: mmaraflow next to this repo) and FW_DIR
# (default: ~/CLionProjects/F407PLC). Needs git, node, curl and rsync. DMGs need JDK 21 (MaraFlow) or 25
# (Maraview) and Maven (on PATH or inside IntelliJ IDEA); the firmware needs cmake and arm-none-eabi-gcc.
# The signing key is ~/.maramat/update-signing.pem, as for release.mjs. GITHUB_TOKEN is optional.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VIEW_DIR="$(cd "$HERE/../.." && pwd)"
FLOW_DIR="${MARAFLOW_DIR:-$(dirname "$VIEW_DIR")/mmaraflow}"
FW_DIR="${FW_DIR:-$HOME/CLionProjects/F407PLC}"
DIST="${UPDATES_DIST:-$VIEW_DIR/cdn/dist/updates}"
CHANNEL_URL="${UPDATES_URL:-https://hmicdn.maramat.cz/updates/manifest.json}"
CHANNEL_BASE="${CHANNEL_URL%/manifest.json}"
SIGNING_KEY="$HOME/.maramat/update-signing.pem"
DRY_RUN="${DRY_RUN:-0}"
NONINTERACTIVE=0
ASSUME_YES=0
CI_TIMEOUT_MIN="${CI_TIMEOUT_MIN:-40}"
PRODUCTS="flow view fw"

if [ -t 1 ]; then
    B=$'\e[1m'; DIM=$'\e[2m'; RED=$'\e[31m'; GRN=$'\e[32m'; YEL=$'\e[33m'; BLU=$'\e[34m'; R=$'\e[0m'
else
    B=''; DIM=''; RED=''; GRN=''; YEL=''; BLU=''; R=''
fi
say()  { printf '%s\n' "$*"; }
step() { printf '\n%s==> %s%s\n' "$B$BLU" "$*" "$R"; }
ok()   { printf '  %s✓%s %s\n' "$GRN" "$R" "$*"; }
warn() { printf '  %s!%s %s\n' "$YEL" "$R" "$*"; }
die()  { printf '\n%sChyba:%s %s\n' "$B$RED" "$R" "$*" >&2; exit 1; }
ask()  {
    [ "$NONINTERACTIVE" = 1 ] && die "neinteraktivní běh se nesmí ptát: $1"
    local a=''; read -r -p "$1" a || true; printf '%s' "$a"
}
confirm() { case "$(ask "$1 [a/N] ")" in a|A|ano|Ano|y|Y|yes) return 0 ;; *) return 1 ;; esac; }

# ---- products: flow = MaraFlow, view = Maraview, fw = Duino-S firmware
p_name()    { case $1 in flow) echo MaraFlow ;; view) echo Maraview ;; fw) echo "Firmware Duino-S" ;; esac; }
p_dir()     { case $1 in flow) echo "$FLOW_DIR" ;; view) echo "$VIEW_DIR" ;; fw) echo "$FW_DIR" ;; esac; }
p_channel() { case $1 in flow) echo maraflow ;; view) echo maraview ;; fw) echo firmware-0407 ;; esac; }
p_release() { case $1 in flow) echo maraflow ;; view) echo maraview ;; fw) echo firmware ;; esac; }
p_app()     { case $1 in flow) echo MaraFlow ;; view) echo Maraview ;; esac; }
p_jdk()     { case $1 in flow) echo 21 ;; view) echo 25 ;; esac; }
is_app()    { [ "$1" != fw ]; }
p_key()     { case $1 in flow|maraflow) echo flow ;; view|maraview) echo view ;; fw|firmware) echo fw ;; esac; }

# per-product state: get k field / set k field value
get() { local n="S_$1_$2"; printf '%s' "${!n-}"; }
set_() { printf -v "S_$1_$2" '%s' "$3"; }

# ---- versions
is_version() { [[ $1 =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; }
ver_cmp() { # prints -1, 0 or 1
    local IFS=. i
    local -a a b
    read -r -a a <<<"$1"; read -r -a b <<<"$2"
    for i in 0 1 2; do
        if [ "${a[i]:-0}" -gt "${b[i]:-0}" ]; then echo 1; return; fi
        if [ "${a[i]:-0}" -lt "${b[i]:-0}" ]; then echo -1; return; fi
    done
    echo 0
}
bump() { # version, patch|minor|major
    local IFS=.
    local -a v
    read -r -a v <<<"$1"
    case $2 in
        patch) echo "${v[0]}.${v[1]}.$((v[2] + 1))" ;;
        minor) echo "${v[0]}.$((v[1] + 1)).0" ;;
        major) echo "$((v[0] + 1)).0.0" ;;
    esac
}
fw_header() { echo "${1:-$FW_DIR}/Core/Inc/plc_hal.h"; }
fw_version_of() { # header file -> x.y.z
    local h=$1 part out=''
    for part in MAJOR MINOR PATCH; do
        out="$out.$(sed -n "s/^#define PLC_HAL_FW_VERSION_${part}[[:space:]]*\([0-9]*\).*/\1/p" "$h")"
    done
    echo "${out#.}"
}
repo_version() {
    if is_app "$1"; then tr -d '[:space:]' <"$(p_dir "$1")/VERSION"; else fw_version_of "$(fw_header)"; fi
}
tag_version() { # version recorded in the tagged commit
    local k=$1 v=$2 d tmp
    d=$(p_dir "$k")
    if is_app "$k"; then
        git -C "$d" show "v$v:VERSION" 2>/dev/null | tr -d '[:space:]'
    else
        tmp=$(mktemp)
        git -C "$d" show "v$v:Core/Inc/plc_hal.h" >"$tmp" 2>/dev/null && fw_version_of "$tmp"
        rm -f "$tmp"
    fi
}

# ---- update channel (read only here; release.mjs verifies the signature before it builds on it)
CHANNEL=''
load_channel() {
    local body code
    code=$(curl -sS -o /dev/null -w '%{http_code}' --max-time 20 "$CHANNEL_URL" 2>/dev/null || true)
    case $code in
        200) body=$(curl -fsS --max-time 20 "$CHANNEL_URL")
             CHANNEL=$(printf '%s' "$body" | node -e '
                 let s = ""; process.stdin.on("data", d => s += d).on("end", () => {
                     const m = JSON.parse(JSON.parse(s).payload);
                     for (const [id, p] of Object.entries(m.products || {})) console.log(id + " " + p.version);
                 });') ;;
        404) CHANNEL='' ;;
        *) die "aktualizační kanál $CHANNEL_URL nejde načíst (HTTP $code)" ;;
    esac
}
channel_version() { printf '%s\n' "$CHANNEL" | awk -v id="$(p_channel "$1")" '$1 == id { print $2 }'; }

# ---- GitHub
gh_slug() { git -C "$(p_dir "$1")" remote get-url origin | sed -E 's#^.*github\.com[:/]##; s#\.git$##'; }
gh_api() {
    local auth=()
    [ -n "${GITHUB_TOKEN:-}" ] && auth=(-H "Authorization: Bearer $GITHUB_TOKEN")
    curl -fsS --max-time 30 -H "Accept: application/vnd.github+json" ${auth[@]+"${auth[@]}"} "https://api.github.com$1"
}
ci_assets() { local k=$1 v=$2; echo "$(p_app "$k")-$v-Setup.exe $(p_app "$k")-$v-x86_64.AppImage"; }

# ---- running steps
WORK=''
WORKTREES=''
cleanup() {
    local status=$? wt
    for wt in $WORKTREES; do git -C "${wt%%|*}" worktree remove --force "${wt#*|}" >/dev/null 2>&1 || true; done
    if [ -n "$WORK" ] && [ -d "$WORK" ]; then
        if [ "$status" = 0 ]; then rm -rf "$WORK"; else say "Výpisy a stažené soubory zůstaly v $WORK" >&2; fi
    fi
}
trap cleanup EXIT

quiet() { # label, command...: output goes to a log, its tail is shown on failure
    local label=$1 log
    shift
    if [ "$DRY_RUN" = 1 ]; then printf '  %s[nanečisto]%s %s\n' "$DIM" "$R" "$label"; return; fi
    log="$WORK/$(printf '%s' "$label" | tr -c 'A-Za-z0-9' '_').log"
    [ -t 1 ] && printf '  … %s' "$label"
    if "$@" >"$log" 2>&1; then
        [ -t 1 ] && printf '\r'
        ok "$label"
    else
        [ -t 1 ] && printf '\n'
        tail -30 "$log" >&2
        die "$label selhalo (celý výpis: $log)"
    fi
}

# ---- checks
check_tools() {
    local t
    for t in git node curl rsync ssh; do command -v "$t" >/dev/null || die "chybí $t"; done
    [ -f "$SIGNING_KEY" ] || die "chybí podepisovací klíč $SIGNING_KEY (záloha je na USB disku)"
}

check_repo() {
    local k=$1 d behind ahead
    d=$(p_dir "$k")
    [ -d "$d/.git" ] || die "$(p_name "$k"): repozitář $d nenalezen (nastav $( [ "$k" = fw ] && echo FW_DIR || echo MARAFLOW_DIR ))"
    [ "$(git -C "$d" symbolic-ref --short -q HEAD || true)" = master ] || die "$(p_name "$k"): $d není na větvi master"
    if [ -n "$(git -C "$d" status --porcelain)" ]; then
        git -C "$d" status --short | head -15 >&2
        die "$(p_name "$k"): $d má necommitnuté změny; commitni je nebo odlož (git stash)"
    fi
    git -C "$d" fetch -q --tags origin master || die "$(p_name "$k"): git fetch selhal"
    behind=$(git -C "$d" rev-list --count HEAD..origin/master)
    ahead=$(git -C "$d" rev-list --count origin/master..HEAD)
    [ "$behind" = 0 ] || die "$(p_name "$k"): master je $behind commitů za origin/master; nejdřív git pull"
    if [ "$ahead" != 0 ]; then
        warn "$(p_name "$k"): s vydáním se pushne i $ahead dosud nepushnutých commitů:"
        git -C "$d" log --oneline origin/master..HEAD | sed 's/^/        /'
    fi
    if is_app "$k"; then
        /usr/libexec/java_home -v "$(p_jdk "$k")" >/dev/null 2>&1 || die "$(p_name "$k") potřebuje JDK $(p_jdk "$k")"
    else
        command -v cmake >/dev/null || die "firmware potřebuje cmake"
        command -v arm-none-eabi-gcc >/dev/null || die "firmware potřebuje arm-none-eabi-gcc"
    fi
}

# ---- interactive choices
choose_version() {
    local k=$1 d repo chan base unfinished='' choice v p1 p2 p3
    d=$(p_dir "$k"); repo=$(repo_version "$k"); chan=$(channel_version "$k")
    if [ -n "$repo" ] && git -C "$d" rev-parse -q --verify "refs/tags/v$repo" >/dev/null && [ "$repo" != "$chan" ]; then
        unfinished=$repo
    fi
    base=$repo
    if [ -n "$chan" ] && [ "$(ver_cmp "$chan" "$repo")" = 1 ]; then base=$chan; fi
    p1=$(bump "$base" patch); p2=$(bump "$base" minor); p3=$(bump "$base" major)

    say ""
    say "${B}$(p_name "$k")${R}  (v repu $repo, na kanálu ${chan:-nic})"
    if [ "$NONINTERACTIVE" = 1 ]; then
        choice=$(get "$k" spec)
        case $choice in
            resume) [ -n "$unfinished" ] || die "$(p_name "$k"): žádné rozpracované vydání k dokončení"; v=$unfinished ;;
            patch) v=$p1 ;;
            minor) v=$p2 ;;
            major) v=$p3 ;;
            *) is_version "$choice" || die "$(p_name "$k"): '$choice' není patch, minor, major, resume ani x.y.z"; v=$choice ;;
        esac
        say "  verze $v"
    else
        [ -n "$unfinished" ] && say "  0) dokončit rozpracované vydání $unfinished (tag v$unfinished už existuje)"
        say "  1) $p1   opravy"
        say "  2) $p2   nové funkce"
        say "  3) $p3   velká změna"
        say "  4) jiná verze"
        while :; do
            choice=$(ask "  Volba [$([ -n "$unfinished" ] && echo 0 || echo 1)]: ")
            [ -z "$choice" ] && { [ -n "$unfinished" ] && choice=0 || choice=1; }
            case $choice in
                0) [ -n "$unfinished" ] && { v=$unfinished; break; } ;;
                1) v=$p1; break ;;
                2) v=$p2; break ;;
                3) v=$p3; break ;;
                4) v=$(ask "  Verze (x.y.z): "); is_version "$v" && break; say "  To není verze ve tvaru x.y.z." ; continue ;;
            esac
            say "  Neplatná volba."
        done
    fi
    if [ "$k" = fw ]; then
        local IFS=.; local -a parts
        read -r -a parts <<<"$v"
        unset IFS
        [ "${parts[0]}" -le 255 ] && [ "${parts[1]}" -le 255 ] && [ "${parts[2]}" -le 255 ] \
            || die "firmware: každá část verze musí být nejvýš 255"
    fi
    [ "$v" = "$chan" ] && die "$(p_name "$k") $v už na kanálu je"
    if [ -n "$chan" ] && [ "$(ver_cmp "$v" "$chan")" != 1 ]; then die "$(p_name "$k"): $v není novější než $chan na kanálu"; fi

    if git -C "$d" rev-parse -q --verify "refs/tags/v$v" >/dev/null; then
        [ "$(tag_version "$k" "$v")" = "$v" ] || die "$(p_name "$k"): tag v$v existuje, ale verze v něm není $v"
        set_ "$k" mode resume
    else
        [ "$(ver_cmp "$v" "$repo")" != -1 ] || die "$(p_name "$k"): $v je nižší než $repo v repu"
        set_ "$k" mode new
    fi
    set_ "$k" ver "$v"
}

read_notes() {
    local k=$1 line notes=''
    say "  Poznámky k vydání, zobrazí se v nabídce aktualizace. Víc řádků, prázdný řádek ukončí:"
    while IFS= read -r -p "  > " line && [ -n "$line" ]; do notes="$notes${notes:+$'\n'}$line"; done
    set_ "$k" notes "$notes"
}

# ---- release steps
bump_and_tag() {
    local k=$1 v d msg
    v=$(get "$k" ver); d=$(p_dir "$k")
    msg="$(p_name "$k") $v"
    [ -n "$(get "$k" notes)" ] && msg="$msg"$'\n\n'"$(get "$k" notes)"
    if is_app "$k"; then
        printf '%s\n' "$v" >"$d/VERSION"
    else
        local IFS=.; local -a p
        read -r -a p <<<"$v"
        unset IFS
        sed -i '' -E \
            -e "s/^(#define PLC_HAL_FW_VERSION_MAJOR[[:space:]]+)[0-9]+/\1${p[0]}/" \
            -e "s/^(#define PLC_HAL_FW_VERSION_MINOR[[:space:]]+)[0-9]+/\1${p[1]}/" \
            -e "s/^(#define PLC_HAL_FW_VERSION_PATCH[[:space:]]+)[0-9]+/\1${p[2]}/" "$(fw_header)"
        [ "$(fw_version_of "$(fw_header)")" = "$v" ] || die "plc_hal.h se nepodařilo upravit"
    fi
    if [ -n "$(git -C "$d" status --porcelain)" ]; then # nothing to commit when the version was already set by hand
        if is_app "$k"; then git -C "$d" commit -q -m "release: $(p_app "$k") $v" -- VERSION
        else git -C "$d" commit -q -m "release: firmware $v" -- Core/Inc/plc_hal.h; fi
    fi
    git -C "$d" tag -a "v$v" -m "$msg"
}

push_tag() { # master and the tag together, so CI only ever sees a tag whose commit is on master
    local k=$1 v d
    v=$(get "$k" ver); d=$(p_dir "$k")
    if git -C "$d" ls-remote --exit-code --tags origin "refs/tags/v$v" >/dev/null 2>&1; then
        ok "tag v$v už je na GitHubu"
        return
    fi
    git -C "$d" merge-base --is-ancestor "v$v" HEAD || die "$(p_name "$k"): tag v$v není na větvi master"
    quiet "push master + v$v ($(gh_slug "$k"))" git -C "$d" push --atomic origin master "refs/tags/v$v"
}

WT=''
worktree_at_tag() { # k: WT = a clean checkout of v<ver>, removed again on exit
    local k=$1 d
    d=$(p_dir "$k"); WT="$WORK/src-$k"
    git -C "$d" worktree add -q --detach "$WT" "v$(get "$k" ver)"
    WORKTREES="$WORKTREES $d|$WT"
}

build_dmg() {
    local k=$1 v wt jh
    v=$(get "$k" ver); worktree_at_tag "$k"; wt=$WT; jh=$(/usr/libexec/java_home -v "$(p_jdk "$k")")
    (cd "$wt" && JAVA_HOME="$jh" PATH="$jh/bin:$PATH" ./build-mac.sh --dmg)
    mkdir -p "$WORK/out-$k"
    cp "$wt/dist/mac/$(p_app "$k")-$v.dmg" "$WORK/out-$k/"
}

build_fw() {
    local v wt
    v=$(get fw ver); worktree_at_tag fw; wt=$WT
    (cd "$wt" && cmake --preset Release && cmake --build build/Release)
    grep -aq "MARAFW:$v:0407;" "$wt/build/Release/F407PLC.bin" || { echo "no MARAFW:$v:0407; tag in the image"; return 1; }
    mkdir -p "$WORK/out-fw"
    cp "$wt/build/Release/F407PLC.bin" "$WORK/out-fw/"
}

wait_ci() {
    local k=$1 v slug sha start now i=0 n missing st
    v=$(get "$k" ver); slug=$(gh_slug "$k")
    sha=$(git -C "$(p_dir "$k")" rev-parse "v$v^{commit}")
    start=$(date +%s)
    while :; do
        missing=''
        for n in $(ci_assets "$k" "$v"); do
            curl -sfIL -o /dev/null --max-time 30 "https://github.com/$slug/releases/download/v$v/$n" || missing="$missing $n"
        done
        if [ -z "$missing" ]; then printf '\r\033[K'; ok "CI dokončilo $(p_app "$k") $v ($(( ($(date +%s) - start) / 60 )) min)"; return; fi
        if [ $((i % 3)) = 0 ]; then
            st=$(gh_api "/repos/$slug/actions/runs?head_sha=$sha&per_page=20" 2>/dev/null | node -e '
                let s = ""; process.stdin.on("data", d => s += d).on("end", () => {
                    try {
                        const bad = JSON.parse(s).workflow_runs.find(r => ["failure", "cancelled", "timed_out"].includes(r.conclusion));
                        if (bad) console.log(bad.html_url);
                    } catch (e) {}
                });' || true)
            [ -n "$st" ] && { printf '\n'; die "CI pro $(p_app "$k") $v selhalo: $st
  Oprav to, pushni opravu a vydej vyšší verzi (tag v$v už je na GitHubu)."; }
        fi
        now=$(date +%s)
        [ $((now - start)) -lt $((CI_TIMEOUT_MIN * 60)) ] || die "CI pro $(p_app "$k") $v nedoběhlo do $CI_TIMEOUT_MIN min: https://github.com/$slug/actions
  Až doběhne, spusť skript znovu a zvol dokončení v$v."
        printf '\r\033[K  … čekám na CI %s %s (%d:%02d, chybí:%s)' "$(p_app "$k")" "$v" $(((now - start) / 60)) $(((now - start) % 60)) "$missing"
        sleep 20
        i=$((i + 1))
    done
}

download_ci() {
    local k=$1 v slug meta n info size digest got
    v=$(get "$k" ver); slug=$(gh_slug "$k")
    mkdir -p "$WORK/out-$k"
    meta=$(gh_api "/repos/$slug/releases/tags/v$v" 2>/dev/null || true)
    for n in $(ci_assets "$k" "$v"); do
        curl -fsSL --retry 3 -o "$WORK/out-$k/$n" "https://github.com/$slug/releases/download/v$v/$n"
        info=$(printf '%s' "$meta" | node -e '
            let s = ""; process.stdin.on("data", d => s += d).on("end", () => {
                try {
                    const a = JSON.parse(s).assets.find(a => a.name === process.argv[1]);
                    if (a) console.log(a.size + " " + (a.digest || "").replace(/^sha256:/, ""));
                } catch (e) {}
            });' "$n" || true)
        got=$(stat -f %z "$WORK/out-$k/$n")
        if [ -n "$info" ]; then
            size=${info%% *}; digest=${info#* }
            [ "$got" = "$size" ] || die "$n: staženo $got B, GitHub uvádí $size B"
            if [ -n "$digest" ]; then
                [ "$(shasum -a 256 "$WORK/out-$k/$n" | cut -d' ' -f1)" = "$digest" ] || die "$n: SHA-256 nesouhlasí s GitHubem"
            fi
            ok "$n ($got B, ověřeno proti GitHubu)"
        else
            warn "$n ($got B; GitHub API nedostupné, velikost neověřena)"
        fi
    done
}

stage() { # k, target, file: sign one file into the local channel (cdn/dist/updates)
    local k=$1 target=$2 file=$3 v name rel copy args
    v=$(get "$k" ver); name=$(basename "$file")
    rel="$(p_channel "$k")/$v/$name"
    if curl -sfI -o /dev/null --max-time 20 "$CHANNEL_BASE/$rel"; then
        # uploaded by an earlier run whose manifest never went live: keep exactly that file
        [ -f "$DIST/$rel" ] || die "$rel už na serveru je, ale ne v $DIST; vydej vyšší verzi"
        copy="$WORK/published-$name"; cp "$DIST/$rel" "$copy"; file=$copy
        warn "$name už je na serveru z dřívějška; zůstává ten soubor"
    else
        rm -f "$DIST/$rel" # staged by an earlier run but never published
    fi
    args=(add "$(p_release "$k")" "$target" "$file" --version "$v")
    [ -n "$(get "$k" notes)" ] && args+=(--notes "$(get "$k" notes)")
    quiet "$(p_name "$k") $v $target podepsán do kanálu" node "$HERE/release.mjs" "${args[@]}"
}

# ---- command line (non-interactive mode)
usage() {
    sed -n '2,/^set -euo/{/^set -euo/d;s/^# \{0,1\}//;p;}' "${BASH_SOURCE[0]}"
}

ARG_SEL=''
parse_args() {
    local arg val k
    while [ $# -gt 0 ]; do
        arg=$1
        case $arg in
            --release|--notes|--notes-file)
                [ $# -ge 2 ] || die "$arg potřebuje hodnotu P=..."
                val=$2; shift ;;
            --release=*|--notes=*|--notes-file=*)
                val=${arg#*=}; arg=${arg%%=*} ;;
        esac
        case $arg in
            --release|--notes|--notes-file)
                case $val in *=*) ;; *) die "$arg: čekám P=hodnota, ne '$val'" ;; esac
                k=$(p_key "${val%%=*}")
                [ -n "$k" ] || die "$arg: neznámý produkt '${val%%=*}' (flow, view, fw)"
                val=${val#*=}
                case $arg in
                    --release)
                        [ -n "$val" ] || die "--release $k=: chybí verze"
                        set_ "$k" spec "$val"
                        case " $ARG_SEL " in *" $k "*) ;; *) ARG_SEL="$ARG_SEL $k" ;; esac ;;
                    --notes) set_ "$k" notes "$val" ;;
                    --notes-file)
                        [ -f "$val" ] || die "--notes-file: soubor $val neexistuje"
                        set_ "$k" notes "$(cat "$val")" ;;
                esac ;;
            --yes|-y) ASSUME_YES=1 ;;
            -h|--help) usage; exit 0 ;;
            *) die "neznámý přepínač $arg (nápověda: --help)" ;;
        esac
        shift
    done
    if [ -n "$ARG_SEL" ]; then
        NONINTERACTIVE=1
    elif [ "$ASSUME_YES" = 1 ]; then
        die "--yes bez --release: řekni, co vydat (např. --release fw=patch)"
    fi
    for k in $PRODUCTS; do
        if [ -n "$(get "$k" notes)" ] && [ -z "$(get "$k" spec)" ]; then
            die "poznámky pro $k bez --release $k=..."
        fi
    done
}

# ---- main
main() {
    local k sel='' choice planned=0 n
    parse_args "$@"
    say "${B}Maramat: vydání nové verze${R}$([ "$DRY_RUN" = 1 ] && printf '  %s(nanečisto: nic se nezmění)%s' "$YEL" "$R")"
    check_tools
    load_channel

    say ""
    printf '     %-18s %-10s %s\n' "produkt" "v repu" "na kanálu"
    n=1
    for k in $PRODUCTS; do
        printf '  %d) %-18s %-10s %s\n' "$n" "$(p_name "$k")" "$(repo_version "$k" 2>/dev/null || echo '?')" "$(channel_version "$k")"
        n=$((n + 1))
    done
    if [ "$NONINTERACTIVE" = 1 ]; then
        sel=$ARG_SEL
    else
        choice=$(ask $'\nCo vydat? (např. 1, nebo 1 3; Enter = nic): ')
        for n in $(printf '%s' "$choice" | tr ',' ' '); do
            case $n in 1) k=flow ;; 2) k=view ;; 3) k=fw ;; *) die "neznámá volba $n" ;; esac
            case " $sel " in *" $k "*) ;; *) sel="$sel $k" ;; esac
        done
    fi
    [ -n "$sel" ] || { say "Nic nevydáno."; exit 0; }

    step "Kontrola repozitářů"
    for k in $sel; do check_repo "$k"; ok "$(p_name "$k"): $(p_dir "$k")"; done

    for k in $sel; do
        choose_version "$k"
        if [ "$NONINTERACTIVE" != 1 ] && { [ "$(get "$k" mode)" = new ] || [ -z "$(get "$k" notes)" ]; }; then
            read_notes "$k"
        fi
    done

    step "Plán"
    for k in $sel; do
        if [ "$(get "$k" mode)" = new ]; then
            say "  $(p_name "$k") $(repo_version "$k") → ${B}$(get "$k" ver)${R}: commit, tag v$(get "$k" ver), push"
        else
            say "  $(p_name "$k") ${B}$(get "$k" ver)${R}: dokončení (tag už existuje)"
        fi
        if is_app "$k"; then
            say "      DMG pro macOS z tagu; Windows + Linux z CI na GitHubu"
        else
            say "      build firmwaru z tagu (Release)"
        fi
        [ -n "$(get "$k" notes)" ] && printf '%s\n' "$(get "$k" notes)" | sed 's/^/      │ /'
        planned=1
    done
    say "  potom podepsání do kanálu a publikace na ${CHANNEL_BASE#https://}"
    [ "$planned" = 1 ] || exit 0
    if [ "$DRY_RUN" = 1 ]; then say ""; say "Nanečisto: tady by se pokračovalo. Nic se nezměnilo."; exit 0; fi
    if [ "$NONINTERACTIVE" = 1 ]; then
        [ "$ASSUME_YES" = 1 ] || { say ""; say "Bez --yes jen plán. Nic se nezměnilo."; exit 0; }
    else
        confirm $'\nVydat?' || { say "Zrušeno, nic se nezměnilo."; exit 0; }
    fi

    WORK=$(mktemp -d "${TMPDIR:-/tmp}/maramat-release.XXXXXX")

    step "Verze, tagy, push"
    for k in $sel; do
        if [ "$(get "$k" mode)" = new ]; then bump_and_tag "$k"; ok "$(p_name "$k") $(get "$k" ver): commit a tag"; fi
        push_tag "$k"
    done

    step "Lokální buildy (CI mezitím staví Windows a Linux)"
    for k in $sel; do
        if is_app "$k"; then
            quiet "$(p_app "$k") $(get "$k" ver) DMG" build_dmg "$k"
        else
            quiet "firmware $(get fw ver)" build_fw
        fi
    done

    for k in $sel; do
        is_app "$k" || continue
        step "CI: $(p_app "$k") $(get "$k" ver)"
        wait_ci "$k"
        download_ci "$k"
    done

    step "Podepsání do aktualizačního kanálu"
    # Start from the live channel manifest so a half-staged previous run is never published accidentally (M26).
    rm -f "$HERE/../dist/updates/manifest.json"
    for k in $sel; do
        if is_app "$k"; then
            v=$(get "$k" ver); app=$(p_app "$k")
            stage "$k" windows-x64 "$WORK/out-$k/$app-$v-Setup.exe"
            stage "$k" linux-x64 "$WORK/out-$k/$app-$v-x86_64.AppImage"
            stage "$k" macos-aarch64 "$WORK/out-$k/$app-$v.dmg"
        else
            stage fw bin "$WORK/out-fw/F407PLC.bin"
        fi
    done

    step "Publikace"
    quiet "deploy na ${CHANNEL_BASE#https://}" "$HERE/deploy.sh"
    load_channel
    publish_ok=1
    for k in $sel; do
        if [ "$(channel_version "$k")" = "$(get "$k" ver)" ]; then
            ok "$(p_name "$k") $(get "$k" ver) je na kanálu"
        else
            warn "$(p_name "$k"): kanál hlásí $(channel_version "$k"), čekal jsem $(get "$k" ver)"
            publish_ok=0
        fi
    done
    [ "$publish_ok" = 1 ] || die "Publikace se nepropsala na ${CHANNEL_BASE#https://}."

    say ""
    say "${B}${GRN}Hotovo.${R} Aplikace nabídnou aktualizaci při příštím startu."
    say "Web maramat.cz si vydání z GitHubu stáhne při další synchronizaci (Administrace → Synchronizovat nyní)."
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then main "$@"; fi
