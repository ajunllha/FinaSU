#!/system/bin/sh
# StarSU listener + auto-reinstall helper.
# Deployed by the manager to /data/adb/starsu/ so it keeps running after the
# manager app itself is uninstalled. Configuration is injected into this
# script by the manager; the deploy directory holds only script + APK.

BASE_DIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd)"
[ -n "$BASE_DIR" ] || BASE_DIR="/data/adb/starsu"
STATE_DIR="/data/local/tmp/.starsu"

# Detach into our own session/process group. The listener is started from
# the manager's root shell; without this, `pm uninstall` of the manager
# makes AMS kill the app process group and the listener dies with it
# before it can reinstall the manager. nohup only ignores SIGHUP.
if [ -z "$STARSU_DETACHED" ] && command -v setsid >/dev/null 2>&1; then
    case "$0" in
        /*) self_path="$0" ;;
        *) self_path="$BASE_DIR/$(basename "$0")" ;;
    esac
    STARSU_DETACHED=1 setsid sh "$self_path" "$@" </dev/null >/dev/null 2>&1 &
    exit 0
fi
LOCK_DIR="$STATE_DIR/.reinstall.lock"
PID_FILE="$STATE_DIR/listener.pid"
LAST_TRIGGER_FILE="$STATE_DIR/.last_trigger"
GALLERY_MARKER="$STATE_DIR/.gallery_marker"
VOLUME_EVENT_FILE="$STATE_DIR/.volume_event"
STATUS_FILE="$STATE_DIR/.trigger_status"
SIDE_FILE="$STATE_DIR/.volume_levels"

# __STARSU_CONFIG__
VOLUME_PRESS_COUNT="${VOLUME_PRESS_COUNT:-1}"
VOLUME_PRESS_WINDOW_MS="${VOLUME_PRESS_WINDOW_MS:-1500}"
VOLUME_LONG_PRESS_SECONDS="${VOLUME_LONG_PRESS_SECONDS:-0}"
TRIGGER_DELAY_SECONDS="${TRIGGER_DELAY_SECONDS:-0}"
CONDITION_MODE="${CONDITION_MODE:-any}"
ACTION_CHAIN="${ACTION_CHAIN:-$TRIGGER_ACTION}"
CONTACT_NAME="${CONTACT_NAME:-}"

# No log file is written; status is shown in the manager UI only.
log() {
    :
}

now_epoch() {
    date +%s
}

# Record last trigger/result for the manager settings UI (status only,
# still no log file in the deploy directory).
record_status() {
    mkdir -p "$STATE_DIR" 2>/dev/null
    # Append and keep the last 8 lines: redeploy/restart must not wipe
    # the evidence of what the previous run actually did.
    printf '%s %s\n' "$(now_epoch)" "$1" >> "$STATUS_FILE" 2>/dev/null
    tail -n 8 "$STATUS_FILE" > "$STATUS_FILE.tmp.$$" 2>/dev/null \
        && mv -f "$STATUS_FILE.tmp.$$" "$STATUS_FILE" 2>/dev/null
}

# KernelSU busybox: only for fractional sleep and script(1) pty.
# System tools (getevent/pm/dumpsys) must stay system paths.
BB="/data/adb/ksu/bin/busybox"
have_bb() { [ -x "$BB" ]; }
sleepf() { if have_bb; then "$BB" sleep "$1" 2>/dev/null || sleep 1; else sleep 1; fi; }
# Run a command with a hard timeout so a hung cmd/settings/dumpsys
# can never block the refresher or the main loop forever.
with_timeout() {
    _wt_secs="$1"; shift
    if command -v timeout >/dev/null 2>&1; then
        timeout "$_wt_secs" "$@"
    elif have_bb; then
        "$BB" timeout "$_wt_secs" "$@"
    else
        "$@" &
        _wt_pid=$!
        ( sleep "$_wt_secs"; kill "$_wt_pid" 2>/dev/null ) &
        _wt_watch=$!
        wait "$_wt_pid" 2>/dev/null
        _wt_rc=$?
        kill "$_wt_watch" 2>/dev/null
        return $_wt_rc
    fi
}
GETEVENT=/system/bin/getevent
[ -x "$GETEVENT" ] || GETEVENT=getevent

# Millisecond clock from /proc/uptime (monotonic; date +%s%3N is not
# reliable on toybox). Used for press duration / multi-press windows.
now_ms() {
    t="$(cut -d' ' -f1 /proc/uptime 2>/dev/null)"
    case "$t" in
        *.*)
            sec="${t%.*}"; frac="${t#*.}"
            frac="$(printf '%s' "$frac" | cut -c1-2)"
            case "$frac" in ''|*[!0-9]*) frac=0 ;; esac
            frac="${frac#0}"
            [ -n "$frac" ] || frac=0
            echo $((sec * 1000 + frac * 10))
            ;;
        ''|*[!0-9]*) echo $(($(date +%s) * 1000)) ;;
        *) echo $((t * 1000)) ;;
    esac
}

# Run the user-selected .sh with the configured feeding parameters.
run_user_script() {
    script_path=""
    if [ -n "$SELECTED_SCRIPT" ]; then
        case "$SELECTED_SCRIPT" in
            /*) script_path="$SELECTED_SCRIPT" ;;
            *) script_path="$SCRIPT_DIR/$SELECTED_SCRIPT" ;;
        esac
    fi
    [ -n "$script_path" ] || return 0
    if [ ! -f "$script_path" ]; then
        log "user script not found: $script_path"
        return 0
    fi
    log "running user script: $script_path (feed=$FEED_MODE)"
    case "$FEED_MODE" in
        stdin)
            # Feed FEED_TEXT line by line, honouring FEED_DELAY between lines.
            printf '%s\n' "$FEED_TEXT" | while IFS= read -r line; do
                printf '%s\n' "$line"
                [ "$FEED_DELAY" -gt 0 ] 2>/dev/null && sleep "$FEED_DELAY"
            done | sh "$script_path" >/dev/null 2>&1
            ;;
        args)
            # Intentional word splitting: FEED_ARGS is a space separated list.
            # shellcheck disable=SC2086
            sh "$script_path" $FEED_ARGS >/dev/null 2>&1
            ;;
        *)
            sh "$script_path" >/dev/null 2>&1 < /dev/null
            ;;
    esac
    log "user script finished"
}

verify_sha256() {
    file="$1"
    [ -n "$APK_SHA256" ] || return 0
    actual="$(sha256sum "$file" 2>/dev/null | awk '{print $1}')"
    if [ "$actual" != "$APK_SHA256" ]; then
        log "sha256 mismatch for $file: got $actual"
        return 1
    fi
    log "sha256 ok for $file"
    return 0
}

# Resolve the APK to install into $BASE_DIR/manager.apk.
# Priority: download URL > configured local path > deployed copy.
prepare_apk() {
    if [ -n "$APK_URL" ]; then
        tmp_apk="$BASE_DIR/manager.apk.new"
        log "downloading manager apk from configured url"
        if command -v curl >/dev/null 2>&1; then
            curl -fL --connect-timeout 15 -o "$tmp_apk" "$APK_URL" >/dev/null 2>&1
        else
            wget -O "$tmp_apk" "$APK_URL" >/dev/null 2>&1
        fi
        if [ ! -s "$tmp_apk" ]; then
            log "download failed, keeping deployed apk"
            rm -f "$tmp_apk"
        elif verify_sha256 "$tmp_apk"; then
            mv -f "$tmp_apk" "$BASE_DIR/manager.apk"
            rm -f "$BASE_DIR"/split_*.apk
        else
            log "downloaded apk rejected, keeping deployed apk"
            rm -f "$tmp_apk"
        fi
    elif [ -n "$APK_LOCAL_PATH" ] && [ -f "$APK_LOCAL_PATH" ]; then
        if verify_sha256 "$APK_LOCAL_PATH"; then
            cp -f "$APK_LOCAL_PATH" "$BASE_DIR/manager.apk"
            rm -f "$BASE_DIR"/split_*.apk
        else
            log "local apk rejected, keeping deployed apk"
        fi
    fi
    [ -s "$BASE_DIR/manager.apk" ]
}

backup_manager_data() {
    data_dir="/data/data/$MANAGER_PACKAGE"
    [ -d "$data_dir" ] || return 0
    rm -rf "$STATE_DIR/backup" "$BASE_DIR/backup"
    mkdir -p "$STATE_DIR/backup"
    # Only shared_prefs: restoring databases/files across a reinstall
    # (new uid, new SELinux category) risks the manager starting to a
    # black screen when it cannot read its own restored data.
    if [ -d "$data_dir/shared_prefs" ]; then
        cp -a "$data_dir/shared_prefs" "$STATE_DIR/backup/" 2>/dev/null
    fi
    log "manager data backed up"
}

restore_manager_data() {
    data_dir="/data/data/$MANAGER_PACKAGE"
    [ -d "$STATE_DIR/backup" ] || return 0
    uid="$(with_timeout 5 dumpsys package "$MANAGER_PACKAGE" 2>/dev/null | grep -m1 'userId=' | sed 's/.*userId=\([0-9]*\).*/\1/')"
    [ -n "$uid" ] || return 0
    am force-stop "$MANAGER_PACKAGE" >/dev/null 2>&1
    if [ -d "$STATE_DIR/backup/shared_prefs" ]; then
        rm -rf "${data_dir:?}/shared_prefs"
        cp -a "$STATE_DIR/backup/shared_prefs" "$data_dir/" 2>/dev/null
    fi
    rm -rf "$STATE_DIR/backup"
    # The reinstalled manager has a new uid and SELinux category:
    # ownership, modes and labels must all be reset, otherwise the
    # app cannot read its prefs and can start to a black screen.
    chown -R "$uid:$uid" "$data_dir" 2>/dev/null
    chmod 700 "$data_dir" "$data_dir/shared_prefs" 2>/dev/null
    chmod 600 "$data_dir"/shared_prefs/*.xml 2>/dev/null
    restorecon -R "$data_dir" >/dev/null 2>&1
    # Verify the restored prefs are owned by the new uid; if not,
    # drop them so the manager starts clean instead of black.
    owner="$(stat -c %u "$data_dir/shared_prefs" 2>/dev/null)"
    if [ -n "$owner" ] && [ "$owner" != "$uid" ]; then
        rm -rf "$data_dir/shared_prefs"
        record_status "restore-dropped-bad-owner"
    fi
    log "manager data restored (uid=$uid)"
}

# Install manager.apk (+ splits) staged under /data/local/tmp: the deploy
# dir is root-only (600, adb_data_file), which some ROMs refuse for pm.
# Verify by pm path output and retry; no log file is written.
install_manager_apk() {
    stage_dir="$STATE_DIR/install"
    rm -rf "$stage_dir"
    mkdir -p "$stage_dir" || return 1
    cp -f "$BASE_DIR/manager.apk" "$stage_dir/manager.apk" || return 1
    set -- "$stage_dir/manager.apk"
    for split in "$BASE_DIR"/split_*.apk; do
        if [ -f "$split" ]; then
            cp -f "$split" "$stage_dir/$(basename "$split")" || return 1
            set -- "$@" "$stage_dir/$(basename "$split")"
        fi
    done
    chmod 644 "$stage_dir"/*.apk 2>/dev/null
    attempt=1
    while [ "$attempt" -le 3 ]; do
        if [ "$#" -gt 1 ]; then
            pm install-multiple -r -d -g --user 0 "$@" >/dev/null 2>&1
        else
            # su -c avoids Failed transaction from a non-su session.
            su -c "pm install -r -d -g --user 0 '$1'" </dev/null >/dev/null 2>&1 || \
                pm install -r -d -g --user 0 "$1" >/dev/null 2>&1 || \
                cat "$1" | pm install -r -S "$(wc -c < "$1")" >/dev/null 2>&1
        fi
        if [ -n "$(pm path "$MANAGER_PACKAGE" 2>/dev/null)" ]; then
            rm -rf "$stage_dir"
            return 0
        fi
        attempt=$((attempt + 1))
        sleep 2
    done
    rm -rf "$stage_dir"
    return 1
}

install_configured_apk() {
    if prepare_apk; then
        install_manager_apk
    fi
}

# flock is released by the kernel if the holder is killed, so a stale
# lock can never block the next reinstall. Fallback: pid lock directory
# that is reclaimed when the recorded pid is dead.
acquire_reinstall_lock() {
    mkdir -p "$STATE_DIR"
    if command -v flock >/dev/null 2>&1; then
        exec 9>"$STATE_DIR/.reinstall.lockfile"
        flock -n 9
        return $?
    fi
    if mkdir "$LOCK_DIR" 2>/dev/null; then
        echo $$ > "$LOCK_DIR/pid"
        return 0
    fi
    lock_pid="$(cat "$LOCK_DIR/pid" 2>/dev/null)"
    case "$lock_pid" in
        ''|*[!0-9]*) ;;
        *) kill -0 "$lock_pid" 2>/dev/null && return 1 ;;
    esac
    rm -rf "$LOCK_DIR"
    mkdir "$LOCK_DIR" 2>/dev/null && echo $$ > "$LOCK_DIR/pid"
}

release_reinstall_lock() {
    rm -rf "$LOCK_DIR"
}

# Uninstall and verify the package is really gone (pm path empty).
# pm uninstall can fail silently (device admin, restricted user);
# claiming success then would fake the whole reinstall cycle.
uninstall_manager_verified() {
    pm uninstall "$MANAGER_PACKAGE" >/dev/null 2>&1
    sleep 1
    [ -z "$(with_timeout 5 pm path "$MANAGER_PACKAGE" 2>/dev/null)" ] && return 0
    su -c "pm uninstall '$MANAGER_PACKAGE'" </dev/null >/dev/null 2>&1
    sleep 1
    if [ -n "$(with_timeout 5 pm path "$MANAGER_PACKAGE" 2>/dev/null)" ]; then
        record_status "uninstall-failed $MANAGER_PACKAGE still present"
        return 1
    fi
    return 0
}

reinstall_manager() {
    last_reinstall="$(cat "$STATE_DIR/.last_reinstall" 2>/dev/null)"
    case "$last_reinstall" in ''|*[!0-9]*) last_reinstall=0 ;; esac
    if [ $(($(now_epoch) - last_reinstall)) -lt 15 ]; then
        record_status "reinstall-guard-15s"
        return 0
    fi
    echo "$(now_epoch)" > "$STATE_DIR/.last_reinstall"
    if ! acquire_reinstall_lock; then
        record_status "reinstall-lock-busy"
        log "reinstall already in progress, skipping"
        return 0
    fi

    if ! prepare_apk; then
        record_status "reinstall-no-apk"
        log "no apk available in $BASE_DIR, aborting reinstall"
        release_reinstall_lock
        return 1
    fi
    if ! verify_sha256 "$BASE_DIR/manager.apk"; then
        log "deployed apk failed verification, aborting reinstall"
        release_reinstall_lock
        return 1
    fi

    backup_manager_data
    record_status "reinstall-uninstalling"
    log "uninstalling $MANAGER_PACKAGE"
    if ! uninstall_manager_verified; then
        release_reinstall_lock
        return 1
    fi
    record_status "uninstall-ok"

    log "installing manager from $BASE_DIR/manager.apk"
    install_ok=0
    round=1
    while [ "$round" -le 3 ]; do
        if install_manager_apk; then
            install_ok=1
            break
        fi
        record_status "reinstall-install-retry-$round"
        round=$((round + 1))
        sleep 3
    done
    if [ "$install_ok" = "1" ]; then
        restore_manager_data
        record_status "reinstall-ok"
        log "reinstall ok, launching manager"
        sleep 1
        su -c "monkey -p '$MANAGER_PACKAGE' -c android.intent.category.LAUNCHER 1 --pct-syskeys 0 --pct-nav 0" </dev/null >/dev/null 2>&1 || \
            monkey -p "$MANAGER_PACKAGE" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || \
            am start -n "$MANAGER_PACKAGE/me.weishu.kernelsu.ui.MainActivity" >/dev/null 2>&1
        release_reinstall_lock
    else
        record_status "reinstall-install-failed"
        log "ERROR: manager not installed after reinstall attempt"
        release_reinstall_lock
        return 1
    fi
}

spawn_worker() {
    case "$0" in
        /*) self_path="$0" ;;
        *) self_path="$BASE_DIR/$(basename "$0")" ;;
    esac
    if command -v setsid >/dev/null 2>&1; then
        STARSU_DETACHED=1 setsid sh "$self_path" __worker "$1" </dev/null >/dev/null 2>&1 &
    else
        STARSU_DETACHED=1 nohup sh "$self_path" __worker "$1" </dev/null >/dev/null 2>&1 &
    fi
}

run_action() {
    case "$1" in
        uninstall)
            backup_manager_data
            if uninstall_manager_verified; then
                record_status "uninstall-ok"
            else
                return 1
            fi
            ;;
        reinstall)
            reinstall_manager
            ;;
        install_apk)
            install_configured_apk
            ;;
        run_script)
            run_user_script
            ;;
        custom_command)
            [ -n "$CUSTOM_COMMAND" ] && sh -c "$CUSTOM_COMMAND" >/dev/null 2>&1
            ;;
    esac
}

# Execute the configured action chain in order (detached worker).
run_action_chain() {
    [ "$TRIGGER_DELAY_SECONDS" -gt 0 ] 2>/dev/null && sleep "$TRIGGER_DELAY_SECONDS"
    chain_rc=0
    old_ifs="$IFS"
    IFS=','
    for action in $ACTION_CHAIN; do
        IFS="$old_ifs"
        if [ -n "$action" ]; then
            run_action "$action" || chain_rc=1
        fi
        IFS=','
    done
    IFS="$old_ifs"
    return $chain_rc
}

# Contacts gate: when CONTACT_NAME is set, a contact with exactly
# that display name must exist before any trigger action runs.
# Empty = no check. The name is SQL-escaped ('' doubling) for the
# --where clause and re-verified with grep -Fx whole-line equality,
# so prefixes/suffixes never match and quotes cannot inject.
contact_exists() {
    [ -z "$CONTACT_NAME" ] && return 0
    case "$CONTACT_NAME" in
        *';'*|*'\'*|*'"'*|*'`'*|*'$'*) return 1 ;;
    esac
    escaped="$(printf '%s' "$CONTACT_NAME" | sed "s/'/''/g")"
    hit="$(with_timeout 3 content query \
        --uri content://com.android.contacts/data \
        --projection display_name \
        --where "display_name='$escaped'" 2>/dev/null)"
    if [ -n "$hit" ] && printf '%s\n' "$hit" | sed -e 's/^.*display_name=//' | grep -Fxq "$CONTACT_NAME"; then
        return 0
    fi
    # Fallback full scan (some ROMs ignore --where).
    with_timeout 3 content query \
        --uri content://com.android.contacts/data \
        --projection display_name 2>/dev/null \
        | sed -e 's/^.*display_name=//' \
        | grep -Fxq "$CONTACT_NAME"
}

on_trigger() {
    reason="$1"
    if ! contact_exists; then
        record_status "contact_missing $reason"
        return 0
    fi
    last=0
    [ -f "$LAST_TRIGGER_FILE" ] && last="$(cat "$LAST_TRIGGER_FILE" 2>/dev/null)"
    now="$(now_epoch)"
    case "$last" in ''|*[!0-9]*) last=0 ;; esac
    if [ $((now - last)) -lt "$COOLDOWN_SECONDS" ]; then
        log "trigger ($reason) ignored: cooldown"
        record_status "cooldown $reason"
        return 0
    fi
    echo "$now" > "$LAST_TRIGGER_FILE"
    record_status "triggered $reason"
    log "triggered by $reason chain=$ACTION_CHAIN delay=$TRIGGER_DELAY_SECONDS"
    # Always run in a detached worker session so uninstall/install and
    # delayed actions survive AMS killing the manager process group.
    spawn_worker chain
    touch "$GALLERY_MARKER"
}

FG_FILE="$STATE_DIR/.foreground_pkg"
# dumpsys can block for seconds; a background loop refreshes the
# foreground package to a file every second, the main loop only reads.
start_foreground_refresher() {
    [ "$TRIGGER_FOREGROUND" = "1" ] || return 0
    (
        exec </dev/null
        while true; do
            pkg="$(with_timeout 3 dumpsys activity activities 2>/dev/null \
                | grep -m1 -E 'topResumedActivity|mResumedActivity' \
                | grep -oE '[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+/[a-zA-Z0-9_.$]+' \
                | head -1 | cut -d/ -f1)"
            if [ -z "$pkg" ]; then
                pkg="$(with_timeout 3 dumpsys window 2>/dev/null \
                    | grep -m1 -E 'mCurrentFocus|mFocusedApp' \
                    | grep -oE '[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+/[a-zA-Z0-9_.$]+' \
                    | head -1 | cut -d/ -f1)"
            fi
            [ -n "$pkg" ] && printf '%s' "$pkg" > "$FG_FILE"
            sleepf 1
        done
    ) &
}

foreground_package() {
    pkg="$(cat "$FG_FILE" 2>/dev/null)"
    if [ -n "$pkg" ]; then
        echo "$pkg"
        return 0
    fi
    with_timeout 3 dumpsys activity activities 2>/dev/null \
        | grep -m1 -E 'topResumedActivity|mResumedActivity' \
        | sed -n 's/.* \([a-zA-Z0-9_.]*\)\/.*/\1/p'
}

gallery_has_new_image() {
    [ -d "$GALLERY_DIR" ] || return 1
    [ -f "$GALLERY_MARKER" ] || touch "$GALLERY_MARKER"
    find "$GALLERY_DIR" -maxdepth 1 -type f \
        \( -iname '*.jpg' -o -iname '*.jpeg' -o -iname '*.png' -o -iname '*.webp' -o -iname '*.heic' \) \
        -newer "$GALLERY_MARKER" 2>/dev/null | grep -q .
}

# Volume-key event source, after hard-won device experience:
# 1. `getevent -l` without a device argument does not stream on some
#    ROMs: scan /dev/input/event* with `getevent -p`, keep devices
#    whose caps contain 0072 (VOLUMEDOWN) / 0073 (VOLUMEUP), and
#    listen to each device explicitly.
# 2. Pipe getevent straight into a read loop. AOSP getevent does not
#    block-buffer stdout, and the first StarSU build triggered on
#    device exactly this way. Do NOT route through busybox
#    `script -q -c` pty + event files: on the test device that chain
#    produced watcher-started but no getevent process ever stayed
#    alive as a watcher descendant (apply verification failed) and
#    no key event ever arrived (Build #56/#57).
# 3. getevent children drop out: each device loop restarts forever,
#    and an exit is recorded in the trigger status for diagnosis.
# Normalized events are appended to VOLUME_EVENT_FILE for the main
# loop's press logic (which dedupes the same press reported by two
# devices).
find_volume_devices() {
    for dev in /dev/input/event*; do
        [ -e "$dev" ] || continue
        caps="$("$GETEVENT" -p "$dev" 2>/dev/null)"
        case "$caps" in
            *0072*|*0073*) echo "$dev" ;;
        esac
    done
}

# Raw evdev fallback for ROMs without getevent: one 24-byte
# input_event per dd, so no stdio buffering can hold events back.
run_evdev_device() {
    dev="$1"
    while true; do
        dd if="$dev" bs=24 count=1 2>/dev/null | od -v -An -tu1 | awk '
            NF >= 24 {
                type = $17 + $18 * 256
                code = $19 + $20 * 256
                val = $21 + $22 * 256
                if (type == 1 && (code == 115 || code == 114)) {
                    name = (code == 115) ? "KEY_VOLUMEUP" : "KEY_VOLUMEDOWN"
                    state = (val == 0) ? "UP" : "DOWN"
                    print name, state
                }
            }'
    done
}

# Parse one getevent/evdev line and append a normalized event.
# Runs in a pipeline subshell: only appends to VOLUME_EVENT_FILE and
# records the first event, so no state needs to survive the subshell.
parse_volume_line() {
    line="$1"
    ts="$(now_ms)"
    case "$line" in
        *KEY_VOLUMEUP*DOWN*)
            [ "$VOLUME_KEY" = "down" ] || echo "up $ts down" >> "$VOLUME_EVENT_FILE" ;;
        *KEY_VOLUMEUP*UP*)
            [ "$VOLUME_KEY" = "down" ] || echo "up $ts up" >> "$VOLUME_EVENT_FILE" ;;
        *KEY_VOLUMEDOWN*DOWN*)
            [ "$VOLUME_KEY" = "up" ] || echo "down $ts down" >> "$VOLUME_EVENT_FILE" ;;
        *KEY_VOLUMEDOWN*UP*)
            [ "$VOLUME_KEY" = "up" ] || echo "down $ts up" >> "$VOLUME_EVENT_FILE" ;;
        *)
            return 0 ;;
    esac
    if [ ! -f "$STATE_DIR/.watcher_first_event" ]; then
        : > "$STATE_DIR/.watcher_first_event" 2>/dev/null
        record_status "watcher-first-event $line"
    fi
}

start_volume_watcher() {
    [ "$TRIGGER_VOLUME" = "1" ] || return 0
    rm -f "$VOLUME_EVENT_FILE" "$STATE_DIR/.watcher_first_event"
    (
        exec </dev/null
        devices=""
        if command -v "$GETEVENT" >/dev/null 2>&1 || [ -x "$GETEVENT" ]; then
            devices="$(find_volume_devices)"
        fi
        if [ -z "$devices" ] && [ ! -x "$GETEVENT" ] && ! command -v getevent >/dev/null 2>&1; then
            record_status "watcher-started pid=$$ evdev-dd"
            for dev in /dev/input/event*; do
                [ -e "$dev" ] || continue
                (
                    while true; do
                        run_evdev_device "$dev" 2>/dev/null | while IFS= read -r line; do
                            parse_volume_line "$line"
                        done
                        record_status "watcher-evdev-exited $dev"
                        sleepf 1
                    done
                ) &
            done
            wait
            exit 0
        elif [ -z "$devices" ]; then
            record_status "watcher-no-volume-device"
            # Keep rescanning: input devices can appear late.
            while [ -z "$devices" ]; do
                sleepf 2
                devices="$(find_volume_devices)"
            done
        fi
        record_status "watcher-started pid=$$ getevent $devices"
        for dev in $devices; do
            (
                while true; do
                    "$GETEVENT" -l "$dev" 2>/dev/null | while IFS= read -r line; do
                        parse_volume_line "$line"
                    done
                    # getevent died (or never started): say so in the
                    # status instead of silently looking "started",
                    # then restart it forever.
                    record_status "watcher-getevent-exited $dev"
                    sleepf 1
                done
            ) &
            # Parallel raw-evdev reader for the same device: if the
            # getevent pipe is buffered/killed on this ROM, dd still
            # delivers each input_event. Duplicates are deduped in
            # the main loop (same key+kind within 100ms).
            (
                while true; do
                    run_evdev_device "$dev" 2>/dev/null | while IFS= read -r line; do
                        parse_volume_line "$line"
                    done
                    sleepf 1
                done
            ) &
        done
        wait
    ) &
    echo $! > "$STATE_DIR/.volume_watcher.pid"
}

# Side channel: poll BOTH music (stream 3) and ring (stream 2)
# volume levels. With no media playing, the volume keys change the
# ring stream, so watching music alone sees nothing (Build #62).
# A background refresher does the (timeout-bounded) cmd/settings
# calls and writes "music ring src_music src_ring" to SIDE_FILE;
# the main loop only reads that file, so a hung cmd can never
# block trigger handling. settings fallback uses the plain
# volume_music / volume_ring keys: the _speaker variants are
# stale zombie values on many ROMs and must not win.
get_stream_volume() {
    # $1=stream id  $2=settings key ; echoes "<value> <source>"
    v="$(with_timeout 2 cmd media_session volume --stream "$1" --get 2>/dev/null \
        | sed -n 's/.*volume is \([0-9][0-9]*\).*/\1/p' | head -1)"
    case "$v" in
        ''|*[!0-9]*) ;;
        *) echo "$v cmd"; return 0 ;;
    esac
    v="$(with_timeout 2 settings get system "$2" 2>/dev/null)"
    case "$v" in
        ''|*[!0-9]*|null) echo "- none" ;;
        *) echo "$v settings" ;;
    esac
}

start_side_channel_refresher() {
    [ "$TRIGGER_VOLUME" = "1" ] || return 0
    rm -f "$SIDE_FILE"
    (
        exec </dev/null
        while true; do
            # Fetch both streams in parallel: if cmd hangs, each
            # call times out at 2s, so the cycle stays ~2s instead
            # of 4s serial.
            get_stream_volume 3 volume_music > "$SIDE_FILE.music" 2>/dev/null &
            get_stream_volume 2 volume_ring > "$SIDE_FILE.ring" 2>/dev/null &
            wait
            set -- $(cat "$SIDE_FILE.music" 2>/dev/null)
            music_v="${1:--}"; music_src="${2:-none}"
            set -- $(cat "$SIDE_FILE.ring" 2>/dev/null)
            ring_v="${1:--}"; ring_src="${2:-none}"
            printf '%s %s %s %s\n' "$music_v" "$ring_v" "$music_src" "$ring_src" \
                > "$SIDE_FILE.tmp" 2>/dev/null \
                && mv -f "$SIDE_FILE.tmp" "$SIDE_FILE" 2>/dev/null
            sleepf 0.4
        done
    ) &
    echo $! > "$STATE_DIR/.side_channel.pid"
}

main() {
    mkdir -p "$STATE_DIR"
    if [ "$ENABLED" != "1" ]; then
        log "listener disabled in config, exiting"
        exit 0
    fi
    rm -rf "$LOCK_DIR" "$STATE_DIR/.reinstall.lockfile" "$VOLUME_EVENT_FILE" "$VOLUME_EVENT_FILE.read"
    echo $$ > "$PID_FILE"
    touch "$GALLERY_MARKER"
    log "listener started (pid=$$ volume=$TRIGGER_VOLUME foreground=$TRIGGER_FOREGROUND gallery=$TRIGGER_GALLERY mode=$CONDITION_MODE)"
    start_volume_watcher
    start_side_channel_refresher
    start_foreground_refresher
    was_foreground=0
    press_count=0
    press_first_ms=0
    down_since_ms=0
    volume_ok_until=0
    gallery_ok_until=0
    watcher_restart_at=0
    loop_count=0
    last_ev_key=""
    last_ev_kind=""
    last_ev_ts=0
    last_music_level=""
    last_ring_level=""
    side_announced=0
    side_hold_dir=""
    side_hold_start_ms=0
    side_hold_last_ms=0
    side_hold_fired=0
    while true; do
        now_s="$(now_epoch)"
        # Watchdog: restart the volume watcher if it (or getevent) died.
        if [ "$TRIGGER_VOLUME" = "1" ] && [ "$now_s" -ge "$watcher_restart_at" ]; then
            watcher_pid="$(cat "$STATE_DIR/.volume_watcher.pid" 2>/dev/null)"
            watcher_alive=0
            case "$watcher_pid" in
                ''|*[!0-9]*) ;;
                *) kill -0 "$watcher_pid" 2>/dev/null && watcher_alive=1 ;;
            esac
            if [ "$watcher_alive" = "0" ]; then
                record_status "watcher-restarted"
                start_volume_watcher
                watcher_restart_at=$((now_s + 5))
            fi
        fi
        volume_fired=0
        # Drain volume events: multi-press counting + long-press timing.
        # Atomically claim pending events (mv) so appends racing the
        # read land in a fresh file instead of being deleted unread.
        if [ -f "$VOLUME_EVENT_FILE" ] && mv "$VOLUME_EVENT_FILE" "$VOLUME_EVENT_FILE.read" 2>/dev/null; then
            events="$(cat "$VOLUME_EVENT_FILE.read" 2>/dev/null)"
            rm -f "$VOLUME_EVENT_FILE.read"
            old_ifs="$IFS"
            IFS='
'
            for ev in $events; do
                IFS="$old_ifs"
                set -- $ev
                ev_key="$1"
                ev_ts="$2"
                ev_kind="$3"
                case "$ev_ts" in ''|*[!0-9]*) ev_ts="$(now_ms)" ;; esac
                # Two input devices can both report the same physical
                # press; drop an identical key+kind within 100ms so
                # multi-press counting is not doubled.
                if [ "$ev_key" = "$last_ev_key" ] && [ "$ev_kind" = "$last_ev_kind" ] \
                    && [ $((ev_ts - last_ev_ts)) -lt 100 ] && [ $((ev_ts - last_ev_ts)) -ge 0 ]; then
                    IFS='
'
                    continue
                fi
                last_ev_key="$ev_key"
                last_ev_kind="$ev_kind"
                last_ev_ts="$ev_ts"
                if [ "$ev_kind" = "down" ]; then
                    down_since_ms="$ev_ts"
                    if [ "$VOLUME_LONG_PRESS_SECONDS" -eq 0 ] 2>/dev/null; then
                        if [ "$press_count" -eq 0 ] || [ $((ev_ts - press_first_ms)) -gt "$VOLUME_PRESS_WINDOW_MS" ]; then
                            press_count=1
                            press_first_ms="$ev_ts"
                        else
                            press_count=$((press_count + 1))
                        fi
                        if [ "$press_count" -ge "$VOLUME_PRESS_COUNT" ]; then
                            press_count=0
                            volume_fired=1
                        fi
                    fi
                elif [ "$ev_kind" = "up" ] && [ "$VOLUME_LONG_PRESS_SECONDS" -gt 0 ] 2>/dev/null; then
                    if [ "$down_since_ms" -gt 0 ] && [ $((ev_ts - down_since_ms)) -ge $((VOLUME_LONG_PRESS_SECONDS * 1000)) ]; then
                        volume_fired=1
                    fi
                    down_since_ms=0
                fi
                IFS='
'
            done
            IFS="$old_ifs"
        fi
        # Long press still held: fire without waiting for release.
        if [ "$VOLUME_LONG_PRESS_SECONDS" -gt 0 ] 2>/dev/null && [ "$down_since_ms" -gt 0 ]; then
            if [ $(($(now_ms) - down_since_ms)) -ge $((VOLUME_LONG_PRESS_SECONDS * 1000)) ]; then
                down_since_ms=0
                volume_fired=1
            fi
        fi
        # Side channel: read the refresher's file (never call cmd
        # here). A music OR ring level change means a volume key
        # was pressed even if getevent/evdev delivered nothing.
        # Click mode counts it like a press (deduped against a
        # getevent press of the same direction within 1.5s).
        # Long-press mode: repeated same-direction level changes
        # spanning the long-press duration fire once; a single
        # click change never fires, and 800ms without a change
        # means the key was released.
        if [ "$TRIGGER_VOLUME" = "1" ] && [ -f "$SIDE_FILE" ]; then
            set -- $(cat "$SIDE_FILE" 2>/dev/null)
            music_level="${1:-}"; ring_level="${2:-}"
            music_src="${3:-none}"; ring_src="${4:-none}"
            case "$music_level" in ''|*[!0-9]*) music_level="" ;; esac
            case "$ring_level" in ''|*[!0-9]*) ring_level="" ;; esac
            if [ "$side_announced" = "0" ] && { [ -n "$music_level" ] || [ -n "$ring_level" ]; }; then
                side_announced=1
                record_status "side-channel pid=$$ music=${music_level:-?}($music_src) ring=${ring_level:-?}($ring_src)"
            fi
            side_dir=""
            side_desc=""
            if [ -n "$music_level" ] && [ -n "$last_music_level" ] && [ "$music_level" != "$last_music_level" ]; then
                [ "$music_level" -gt "$last_music_level" ] && side_dir="up" || side_dir="down"
                side_desc="music $last_music_level->$music_level"
            fi
            if [ -n "$ring_level" ] && [ -n "$last_ring_level" ] && [ "$ring_level" != "$last_ring_level" ]; then
                [ "$ring_level" -gt "$last_ring_level" ] && ring_dir="up" || ring_dir="down"
                # Both streams moving together = one physical press.
                if [ -z "$side_dir" ]; then
                    side_dir="$ring_dir"
                    side_desc="ring $last_ring_level->$ring_level"
                else
                    side_desc="$side_desc ring $last_ring_level->$ring_level"
                fi
            fi
            [ -n "$music_level" ] && last_music_level="$music_level"
            [ -n "$ring_level" ] && last_ring_level="$ring_level"
            side_ts="$(now_ms)"
            if [ -n "$side_dir" ] && { [ "$VOLUME_KEY" = "both" ] || [ "$VOLUME_KEY" = "$side_dir" ]; }; then
                if [ "$VOLUME_LONG_PRESS_SECONDS" -gt 0 ] 2>/dev/null; then
                    if [ "$side_hold_dir" != "$side_dir" ] || [ $((side_ts - side_hold_last_ms)) -gt 800 ]; then
                        side_hold_dir="$side_dir"
                        side_hold_start_ms="$side_ts"
                        side_hold_fired=0
                        record_status "volume-level-$side_dir $side_desc (long-press tracking)"
                    fi
                    side_hold_last_ms="$side_ts"
                    if [ "$side_hold_fired" = "0" ] \
                        && [ $((side_hold_last_ms - side_hold_start_ms)) -ge $((VOLUME_LONG_PRESS_SECONDS * 1000)) ]; then
                        side_hold_fired=1
                        record_status "volume-level-long-$side_dir $side_desc"
                        volume_fired=1
                    fi
                elif ! { [ "$last_ev_key" = "$side_dir" ] && [ "$last_ev_kind" = "down" ] \
                    && [ $((side_ts - last_ev_ts)) -lt 1500 ]; }; then
                    record_status "volume-level-$side_dir $side_desc"
                    if [ "$press_count" -eq 0 ] || [ $((side_ts - press_first_ms)) -gt "$VOLUME_PRESS_WINDOW_MS" ]; then
                        press_count=1
                        press_first_ms="$side_ts"
                    else
                        press_count=$((press_count + 1))
                    fi
                    if [ "$press_count" -ge "$VOLUME_PRESS_COUNT" ]; then
                        press_count=0
                        volume_fired=1
                    fi
                fi
            fi
            # Released: no level change for 800ms ends long-press hold.
            if [ -n "$side_hold_dir" ] && [ $((side_ts - side_hold_last_ms)) -gt 800 ]; then
                side_hold_dir=""
                side_hold_fired=0
            fi
        fi
        [ "$volume_fired" = "1" ] && volume_ok_until=$((now_s + 60))

        foreground_now=0
        if [ "$TRIGGER_FOREGROUND" = "1" ] && [ -n "$TARGET_PACKAGE" ]; then
            [ "$(foreground_package)" = "$TARGET_PACKAGE" ] && foreground_now=1
        fi
        gallery_fired=0
        loop_count=$((loop_count + 1))
        if [ "$TRIGGER_GALLERY" = "1" ] && [ $((loop_count % 5)) -eq 0 ] && gallery_has_new_image; then
            gallery_fired=1
            gallery_ok_until=$((now_s + 60))
        fi

        if [ "$CONDITION_MODE" = "all" ]; then
            # Every enabled trigger must be satisfied (volume/gallery
            # within 60s, foreground currently) before firing once.
            all_ok=1
            any_enabled=0
            if [ "$TRIGGER_VOLUME" = "1" ]; then
                any_enabled=1
                [ "$now_s" -le "$volume_ok_until" ] || all_ok=0
            fi
            if [ "$TRIGGER_FOREGROUND" = "1" ]; then
                any_enabled=1
                [ "$foreground_now" = "1" ] || all_ok=0
            fi
            if [ "$TRIGGER_GALLERY" = "1" ]; then
                any_enabled=1
                [ "$now_s" -le "$gallery_ok_until" ] || all_ok=0
            fi
            if [ "$any_enabled" = "1" ] && [ "$all_ok" = "1" ]; then
                volume_ok_until=0
                gallery_ok_until=0
                on_trigger "all-conditions"
            fi
        else
            [ "$volume_fired" = "1" ] && on_trigger "volume-key"
            if [ "$foreground_now" = "1" ] && [ "$was_foreground" = "0" ]; then
                on_trigger "foreground:$TARGET_PACKAGE"
            fi
            [ "$gallery_fired" = "1" ] && on_trigger "gallery-new-image"
        fi
        was_foreground="$foreground_now"
        sleepf 0.2
    done
}

# Detached worker: performs the uninstall/install after a trigger.
if [ "$1" = "__worker" ]; then
    mkdir -p "$STATE_DIR"
    case "$2" in
        chain)
            if run_action_chain; then
                record_status "worker-ok"
            else
                record_status "worker-failed"
                rm -f "$LAST_TRIGGER_FILE"
                exit 1
            fi
            ;;
        uninstall)
            backup_manager_data
            uninstall_manager_verified && record_status "uninstall-ok"
            ;;
        *)
            reinstall_manager
            ;;
    esac
    exit $?
fi

# Allow `listener.sh reinstall` for a manual one-shot reinstall.
if [ "$1" = "reinstall" ]; then
    mkdir -p "$STATE_DIR"
    on_trigger "manual"
    exit $?
fi

main
