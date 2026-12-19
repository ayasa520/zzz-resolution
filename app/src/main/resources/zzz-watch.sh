# Run with sh -c by AutoWatcher. All paths and identifiers are positional parameters.
USER_ID=$1; PKG=$2; COMP=$3; LOG_DIR=$4; ALT_LOG_DIR=$5
TOKEN=$6; STATE=$7; ACTIVE=$8; PERCENT=$9; shift 9
BOOT=$1; ORIGINAL=$2; RESIZE_BEFORE=${3:-UNAVAILABLE}; UNDO=${4:-keep}
umask 077

token_ok() {
    [ -f "$STATE" ] && read -r owner token rest < "$STATE" && [ "$token" = "$TOKEN" ]
}

game_pid() {
    set -- $(pidof "$PKG" 2>/dev/null)
    # Never pick a different Android user's process just because pidof lists it first.
    for p in "$@"; do
        if [ "$p" = "$LAST_PID" ]; then echo "$p"; return; fi
    done
    ps -A -o PID,UID,NAME 2>/dev/null | awk -v user="$USER_ID" -v pkg="$PKG" \
        '$3 == pkg && int($2 / 100000) == user {print $1; exit}'
}

game_focused() {
    focus=$(dumpsys window displays 2>/dev/null | grep -E 'mCurrentFocus=|mFocusedApp=')
    case "$focus" in
        *mCurrentFocus=Window*) focus=$(echo "$focus" | grep 'mCurrentFocus=') ;;
        *mFocusedApp=ActivityRecord*) ;;
        *) focus=$(dumpsys activity activities 2>/dev/null | grep -E 'mResumedActivity:|topResumedActivity=') ;;
    esac
    case "$focus" in *" $PKG/"*) return 0 ;; *) return 1 ;; esac
}

# Print both effective size and wm argument needed to reproduce this state.
screen() {
    wm size 2>/dev/null | awk '
        {s = tolower($0); gsub(/[[:space:]]/, "", s); gsub(/×/, "x", s)}
        s ~ /^physicalsize:[0-9]+x[0-9]+$/ {phys = substr(s, 14)}
        s ~ /^overridesize:[0-9]+x[0-9]+$/ {over = substr(s, 14)}
        END {if (phys) print (over ? over : phys), (over && over != phys ? over : "reset")}'
}

restore_size() {
    tries=0
    while [ "$tries" -lt 3 ]; do
        token_ok || exit 0
        set -- $(screen)
        if [ "$1" = "$BOOT" ]; then
            token_ok || exit 0
            wm size "$ORIGINAL" >/dev/null 2>&1
            set -- $(screen)
            [ "$2" = "$ORIGINAL" ] && return 0
        elif [ -n "$1" ]; then
            # A different app or the user already changed the screen. Leave it alone.
            return 2
        fi
        tries=$((tries + 1))
        sleep 0.5
    done
    return 1
}

undo_resize() {
    case "$RESIZE_BEFORE/$UNDO" in DEFAULT/reset|DISABLED/disable) ;; *) return ;; esac
    # Only undo an override which is still the one we set. Never use a killing
    # reset as a fallback when the platform lacks --no-kill.
    dumpsys platform_compat 2>/dev/null | awk -v pkg="$PKG" '
        /name=FORCE_RESIZE_APP/ {
            gsub(/[[:space:]]/, "")
            n = split($0, entries, /[,{};]/)
            for (i = 1; i <= n; i++) if (entries[i] == pkg "=true") found = 1
        }
        END {exit !found}' || return
    token_ok || exit 0
    am compat "$UNDO" --no-kill FORCE_RESIZE_APP "$PKG" >/dev/null 2>&1
}

finish() {
    token_ok || exit 0
    bring_back=0
    if [ "$1" != "exit" ] && [ "$(game_pid)" = "$PID" ] &&
            [ "$(screen | cut -d ' ' -f 1)" = "$BOOT" ] && game_focused; then
        token_ok || exit 0
        am start --user "$USER_ID" -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1 ||
            input keyevent KEYCODE_HOME >/dev/null 2>&1
        bring_back=1
        sleep 1.5
    fi
    restore_size
    result=$?
    token_ok || exit 0
    if [ "$bring_back" = 1 ] && [ "$result" != 2 ]; then
        sleep 1.2
        token_ok || exit 0
        if [ "$(game_pid)" = "$PID" ]; then
            am start --user "$USER_ID" -a android.intent.action.MAIN -c android.intent.category.LAUNCHER \
                -f 0x10200000 -n "$COMP" >/dev/null 2>&1 ||
                am start --user "$USER_ID" -n "$COMP" >/dev/null 2>&1
        fi
    fi
    token_ok || exit 0
    if [ "$result" != 1 ]; then undo_resize; fi
    token_ok || exit 0
    if [ "$1" != "scene" ] || [ "$result" != 0 ] || [ "$(game_pid)" != "$PID" ]; then
        : > "$ACTIVE" 2>/dev/null
        rm -f "$ACTIVE" 2>/dev/null
    fi
    # Keep the recovery data if wm failed so manual recovery can try again.
    if [ "$result" != 1 ] && token_ok; then
        : > "$STATE" 2>/dev/null
        rm -f "$STATE" 2>/dev/null
    fi
    exit 0
}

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

latest_log() {
    if [ -n "$ALT_LOG_DIR" ]; then
        ls -t "$LOG_DIR"/[Nn][Aa][Pp]_*.[Ll][Oo][Gg] "$ALT_LOG_DIR"/[Nn][Aa][Pp]_*.[Ll][Oo][Gg] 2>/dev/null
    else
        ls -t "$LOG_DIR"/[Nn][Aa][Pp]_*.[Ll][Oo][Gg] 2>/dev/null
    fi | head -n 1
}

snapshot_logs() {
    SINCE=$(date +%s.%3N)
    LOG=$(latest_log)
    set -- $(stat -c '%i %s %Y %y' "$LOG" 2>/dev/null)
    INODE=$1; LENGTH=${2:-0}; STAMP=$3-$5; SKIP=$LENGTH
    # A reused filename can be truncated and already longer than its old length at
    # the first poll. Check the old boundary once, without retaining any log text.
    BOUNDARY=""
    if [ "$SKIP" -gt 0 ]; then BOUNDARY=$(tail -c 128 "$LOG" 2>/dev/null | cksum); fi
    PHASE=login; LAST_PROGRESS=-1
}

scene_loaded() {
    file=$(latest_log)
    if [ -n "$file" ] && [ -r "$file" ]; then
        set -- $(stat -c '%i %s %Y %y' "$file" 2>/dev/null)
        if [ "$#" -ge 3 ] && [ "$3" -ge "${SINCE%.*}" ]; then
            if [ "$file" != "$LOG" ] || [ "$1" != "$INODE" ] || [ "$2" -lt "$LENGTH" ]; then
                # The next part of a scene can be in another file.
                LOG=$file; INODE=$1; LENGTH=0; SKIP=0; BOUNDARY=""
            fi
            if [ "$2" -ne "$LENGTH" ] || [ "$3-$5" != "$STAMP" ]; then
                LENGTH=$2; STAMP=$3-$5
                if [ "$SKIP" -gt 0 ] && [ -n "$BOUNDARY" ]; then
                    count=$((SKIP < 128 ? SKIP : 128))
                    prefix=$(tail -c "+$((SKIP - count + 1))" "$LOG" 2>/dev/null | head -c "$count" | cksum)
                    if [ "$prefix" != "$BOUNDARY" ]; then SKIP=0; fi
                    BOUNDARY=""
                fi
                if [ "$LENGTH" -gt "$SKIP" ]; then
                    count=$((LENGTH - SKIP))
                    set -- $(tail -c "+$((SKIP + 1))" "$LOG" 2>/dev/null | head -c "$count" | scene_phase "$PHASE" "$count")
                    if [ "$#" -eq 2 ]; then
                        [ "$1" = scene ] && return 0
                        if [ "$1" != "$PHASE" ] || [ "$LAST_PROGRESS" -lt 0 ]; then LAST_PROGRESS=$T; fi
                        PHASE=$1; SKIP=$((SKIP + $2))
                    fi
                fi
            fi
        fi
    fi
    # Some builds still write unrelated file logs while publishing scene events only to logcat.
    if { [ "$LAST_PROGRESS" -lt 0 ] && [ $((T % 2)) -eq 0 ]; } ||
            { [ $((T - LAST_PROGRESS)) -ge 5 ] && [ $((T % 5)) -eq 0 ]; }; then
        # Only this launch and this process. Nothing from logcat is saved.
        phase=$(logcat -b main -d -v raw --pid="$PID" -t "$SINCE" \
            -e 'CloseLoginSuccess|OnClickEnterGame|PrepareNextSceneData|OnAllLoadingFadeOut|EnterScene|SceneSwitch|SwitchLoginState|OnAvatarLoadFinished|OnAllEntityLoadFinish' \
            2>/dev/null | scene_phase login)
        [ "$phase" = scene ] && return 0
    fi
    return 1
}

# Fail before the worker changes the screen if this shell cannot read it back.
[ -n "$(screen)" ] || exit 1
snapshot_logs
token_ok || exit 1
printf '%s %s %s %s %s %s %s %s\n' "$$" "$TOKEN" "$USER_ID" "$PKG" "$PERCENT" "$BOOT" "$ORIGINAL" "$RESIZE_BEFORE" > "$STATE" || exit 1
LAST_PID=""; DEAD=0; T=0
while [ "$T" -lt 7200 ]; do
    token_ok || exit 0
    PID=$(game_pid)
    if [ -n "$PID" ]; then
        DEAD=0
        if [ "$PID" != "$LAST_PID" ]; then
            if [ -n "$LAST_PID" ]; then snapshot_logs; fi
            token_ok || exit 0
            printf '%s %s %s\n' "$PID" "$PERCENT" "$PKG" > "$ACTIVE" 2>/dev/null
            if [ "$(id -u)" = 0 ]; then chown 2000:2000 "$ACTIVE" 2>/dev/null; fi
            chmod 600 "$ACTIVE" 2>/dev/null
            LAST_PID=$PID
        fi
        if scene_loaded; then
            sleep 1.2
            token_ok || exit 0
            [ "$(game_pid)" = "$PID" ] && finish scene
        fi
    elif [ -n "$LAST_PID" ]; then
        DEAD=$((DEAD + 1))
        [ "$DEAD" -ge 2 ] && finish exit
    elif [ "$T" -ge 25 ]; then
        finish exit
    fi
    sleep 1
    T=$((T + 1))
done
finish timeout
