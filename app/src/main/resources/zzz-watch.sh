# Java owns the launch and verifies the user, package and PID. This observer
# only snapshots logs before launch and reports a scene by exiting successfully.
[ "$#" -eq 4 ] || exit 1
LOG_DIR=$3; ALT_LOG_DIR=$4
TIMEOUT=1800
trap 'exit 1' HUP INT TERM PIPE

# The login screen itself emits all three scene events. Require evidence of leaving
# login first, or the ordered loading of an avatar and the rest of the world.
scene_phase() {
    # In file mode return a byte count as well. Do not consume a partially written
    # line, which may be the start of either EnterScene or EnterSceneFailed.
    LC_ALL=C awk -v phase="$1" -v limit="${2:-0}" '
        {
            if (limit > 0) {
                n = length($0) + 1
                if (consumed + n > limit) next
                consumed += n
            }
            s = tolower($0)
            # Leaving the login flow can also emit CloseLoginSuccess and EnterScene.
            # Once aborted, wait for a fresh login instead of accepting the next login scene.
            if (s ~ /sceneswitch[[:space:]]*(:|：)[[:space:]]*退出流程启动/ ||
                s ~ /switchloginstate.*-->[[:space:]]*\[(notready|enterserver|extradownloadpackage)\]/) {
                phase = "login"
                next
            }
            if (phase == "ready") {
                if (s ~ /(^|[^a-z0-9_])(onallloadingfadeout|enterscene)([^a-z0-9_]|$)/ ||
                    s ~ /sceneswitch[[:space:]]*(:|：)[[:space:]]*完成切换/) {phase = "scene"; exit}
                next
            }
            if (s ~ /(^|[^a-z0-9_])closeloginsuccess([^a-z0-9_]|$)/ ||
                (phase == "clicked" && s ~ /(^|[^a-z0-9_])preparenextscenedata([^a-z0-9_]|$)/) ||
                (phase == "avatar" && s ~ /(^|[^a-z0-9_])onallentityloadfinish([^a-z0-9_]|$)/)) {
                phase = "ready"
            } else if (s ~ /onclickentergame[[:space:]]+state[[:space:]]*=[[:space:]]*entergame([^a-z0-9_]|$)/) {
                phase = "clicked"
            } else if (s ~ /(^|[^a-z0-9_])onavatarloadfinished([^a-z0-9_]|$)/) {
                phase = "avatar"
            }
        }
        END {
            if (limit > 0) printf "%s %.0f\n", phase, consumed
            else print phase
        }'
}

select_log() {
    mode=$1
    set -- "$LOG_DIR"/[Nn][Aa][Pp]_*.[Ll][Oo][Gg]
    if [ -n "$ALT_LOG_DIR" ]; then
        set -- "$@" "$ALT_LOG_DIR"/[Nn][Aa][Pp]_*.[Ll][Oo][Gg]
    fi
    # Another pre-existing log may become the newest after deletion or rotation.
    # Keep only its file identity and initial byte offset, never its contents.
    if [ "$mode" = snapshot ]; then OFFSETS=$(stat -c '%d:%i %s' "$@" 2>/dev/null); fi
    files=$(ls -td "$@" 2>/dev/null)
    # Rotation can leave both parts with exactly the same timestamp. Prefer
    # the newly created part, then keep following it while the tie persists.
    file=$(printf '%s\n' "$files" | {
        newest=
        while IFS= read -r path; do
            [ -f "$path" ] && [ -r "$path" ] || continue
            if [ -n "$newest" ] && [ "$newest" -nt "$path" ]; then break; fi
            case "$SEEN" in
                *"$path"*) if [ -z "$newest" ] || [ "$path" = "$LOG" ]; then newest=$path; fi ;;
                *) newest=$path; break ;;
            esac
        done
        printf '%s\n' "$newest"
    })
    SEEN=$files
}

# Compare the last consumed bytes on each append. A reused file can be truncated
# and already longer than the old offset between polls. Retain no log content.
boundary() {
    count=$((SKIP < 128 ? SKIP : 128))
    tail -c "+$((SKIP - count + 1))" "$LOG" 2>/dev/null | head -c "$count" | cksum
}

snapshot_logs() {
    SINCE=$(date +%s.%3N)
    # Some alternative date implementations omit fractional seconds.
    case "$SINCE" in *.[0-9][0-9][0-9]) ;; *) SINCE=$(date +%s).000 || exit 1 ;; esac
    SEEN=; LOG=
    select_log snapshot
    LOG=$file
    set -- $(stat -c '%d:%i %s %Y %y' "$LOG" 2>/dev/null)
    INODE=$1; LENGTH=${2:-0}; STAMP=$3-$5; SKIP=$LENGTH
    if [ "$SKIP" -gt 0 ]; then BOUNDARY=$(boundary); fi
    PHASE=login; LAST_PROGRESS=-1
}

scan_log() {
    LOG=$1
    set -- $(stat -c '%d:%i %s %Y %y' "$LOG" 2>/dev/null)
    [ "$#" -ge 3 ] && [ "$3" -ge "${SINCE%.*}" ] || return 1
    if [ "$1" != "$INODE" ]; then
        # The gate and the completion event can be in different files.
        SKIP=$(printf '%s\n' "$OFFSETS" | awk -v id="$1" -v size="$2" '
            $1 == id && $2 <= size {offset=$2; exit} END {printf "%.0f\n", offset}')
        if [ "$SKIP" -gt 0 ]; then BOUNDARY=$(boundary); fi
    elif [ "$2" -lt "$LENGTH" ]; then
        SKIP=0
    elif [ "$2" = "$LENGTH" ] && [ "$3-$5" = "$STAMP" ]; then
        return 1
    elif [ "$SKIP" -gt 0 ] && [ "$(boundary)" != "$BOUNDARY" ]; then
        SKIP=0
    fi
    INODE=$1; LENGTH=$2; STAMP=$3-$5
    [ "$LENGTH" -gt "$SKIP" ] || return 1
    count=$((LENGTH - SKIP))
    set -- $(tail -c "+$((SKIP + 1))" "$LOG" 2>/dev/null | head -c "$count" | scene_phase "$PHASE" "$count")
    [ "$#" -eq 2 ] || return 1
    [ "$1" = scene ] && return 0
    if [ "$1" != "$PHASE" ] || [ "$LAST_PROGRESS" -lt 0 ]; then LAST_PROGRESS=$T; fi
    PHASE=$1; SKIP=$((SKIP + $2))
    if [ "$2" -gt 0 ]; then BOUNDARY=$(boundary); fi
    return 1
}

scene_loaded() {
    select_log poll
    if [ -n "$file" ]; then
        # Drain a final append to the old log before switching to the new one.
        if [ -n "$LOG" ] && [ "$file" != "$LOG" ] && scan_log "$LOG"; then return 0; fi
        if scan_log "$file"; then return 0; fi
    fi
    # Some builds write unrelated file logs while publishing scene events only
    # to logcat. Parse this launch and this PID independently of the file gate.
    if { [ "$LAST_PROGRESS" -lt 0 ] && [ $((T % 2)) -eq 0 ]; } ||
            { [ $((T - LAST_PROGRESS)) -ge 5 ] && [ $((T % 5)) -eq 0 ]; }; then
        phase=$(logcat -b main -d -v raw --pid="$PID" -t "$SINCE" \
            -e 'CloseLoginSuccess|OnClickEnterGame|PrepareNextSceneData|OnAllLoadingFadeOut|EnterScene|SceneSwitch|SwitchLoginState|OnAvatarLoadFinished|OnAllEntityLoadFinish' \
            2>/dev/null | scene_phase login)
        [ "$phase" = scene ] && return 0
    fi
    return 1
}

snapshot_logs
printf 'READY\n' || exit 1
# Android's mksh supports a timed read. On strictly POSIX host shells Java
# enforces the same deadline and closes the pipe on cancellation.
if [ -n "$KSH_VERSION$BASH_VERSION" ]; then
    IFS= read -r -t "$TIMEOUT" PID || exit 1
else
    IFS= read -r PID || exit 1
fi
case "$PID" in ''|0*|*[!0-9]*) exit 1 ;; esac

T=0
while [ "$T" -lt "$TIMEOUT" ] && [ -d "/proc/$PID" ] && [ -d "/proc/$PPID" ]; do
    if scene_loaded; then
        [ -d "/proc/$PID" ] && [ -d "/proc/$PPID" ] && exit 0
        exit 1
    fi
    sleep 1 || exit 1
    T=$((T + 1))
done
exit 1
