#!/system/bin/sh
# StarSU listener + auto-reinstall helper.
# Deployed by the manager to /data/adb/starsu/ so it keeps running after the
# manager app itself is uninstalled. Configuration lives in config.sh next to
# this script and is rewritten by the manager whenever settings change.

BASE_DIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd)"
[ -n "$BASE_DIR" ] || BASE_DIR="/data/adb/starsu"
CONFIG_FILE="$BASE_DIR/config.sh"
LOCK_DIR="$BASE_DIR/.reinstall.lock"
PID_FILE="$BASE_DIR/listener.pid"
LAST_TRIGGER_FILE="$BASE_DIR/.last_trigger"
GALLERY_MARKER="$BASE_DIR/.gallery_marker"
VOLUME_EVENT_FILE="$BASE_DIR/.volume_event"

# Defaults, overridden by config.sh.
MANAGER_PACKAGE="me.yuki.fina"
ENABLED=0
TRIGGER_VOLUME=0
VOLUME_KEY="both"
TRIGGER_FOREGROUND=0
TARGET_PACKAGE=""
TRIGGER_GALLERY=0
GALLERY_DIR="/sdcard/DCIM/Camera"
SCRIPT_DIR="/sdcard/scripts"
SELECTED_SCRIPT=""
FEED_MODE="none"
FEED_TEXT=""
FEED_ARGS=""
FEED_DELAY=0
APK_URL=""
APK_LOCAL_PATH=""
APK_SHA256=""
COOLDOWN_SECONDS=60
POLL_SECONDS=2

# shellcheck disable=SC1090
[ -f "$CONFIG_FILE" ] && . "$CONFIG_FILE"

# No log file is written; status is shown in the manager UI only.
log() {
    :
}

now_epoch() {
    date +%s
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
    rm -rf "$BASE_DIR/backup"
    mkdir -p "$BASE_DIR/backup"
    for sub in shared_prefs files databases; do
        if [ -d "$data_dir/$sub" ]; then
            cp -a "$data_dir/$sub" "$BASE_DIR/backup/" 2>/dev/null
        fi
    done
    log "manager data backed up"
}

restore_manager_data() {
    data_dir="/data/data/$MANAGER_PACKAGE"
    [ -d "$BASE_DIR/backup" ] || return 0
    uid="$(dumpsys package "$MANAGER_PACKAGE" 2>/dev/null | grep -m1 'userId=' | sed 's/.*userId=\([0-9]*\).*/\1/')"
    [ -n "$uid" ] || return 0
    am force-stop "$MANAGER_PACKAGE" >/dev/null 2>&1
    for sub in shared_prefs files databases; do
        if [ -d "$BASE_DIR/backup/$sub" ]; then
            rm -rf "${data_dir:?}/$sub"
            cp -a "$BASE_DIR/backup/$sub" "$data_dir/" 2>/dev/null
        fi
    done
    chown -R "$uid:$uid" "$data_dir" 2>/dev/null
    restorecon -R "$data_dir" >/dev/null 2>&1
    log "manager data restored (uid=$uid)"
}

reinstall_manager() {
    if ! mkdir "$LOCK_DIR" 2>/dev/null; then
        log "reinstall already in progress, skipping"
        return 0
    fi
    trap 'rmdir "$LOCK_DIR" 2>/dev/null' EXIT INT TERM

    if ! prepare_apk; then
        log "no apk available in $BASE_DIR, aborting reinstall"
        return 1
    fi
    if ! verify_sha256 "$BASE_DIR/manager.apk"; then
        log "deployed apk failed verification, aborting reinstall"
        return 1
    fi

    backup_manager_data
    log "uninstalling $MANAGER_PACKAGE"
    pm uninstall "$MANAGER_PACKAGE" >/dev/null 2>&1

    # Split APKs were deployed alongside the base APK when present.
    set -- "$BASE_DIR/manager.apk"
    for split in "$BASE_DIR"/split_*.apk; do
        [ -f "$split" ] && set -- "$@" "$split"
    done
    if [ "$#" -gt 1 ]; then
        log "installing manager (base + $(( $# - 1 )) splits)"
        pm install-multiple -r "$@" >/dev/null 2>&1
    else
        log "installing manager from $BASE_DIR/manager.apk"
        pm install -r "$BASE_DIR/manager.apk" >/dev/null 2>&1
    fi

    if pm path "$MANAGER_PACKAGE" >/dev/null 2>&1; then
        restore_manager_data
        log "reinstall ok, launching manager"
        monkey -p "$MANAGER_PACKAGE" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
    else
        log "ERROR: manager not installed after reinstall attempt"
        return 1
    fi
}

on_trigger() {
    reason="$1"
    last=0
    [ -f "$LAST_TRIGGER_FILE" ] && last="$(cat "$LAST_TRIGGER_FILE" 2>/dev/null)"
    now="$(now_epoch)"
    case "$last" in ''|*[!0-9]*) last=0 ;; esac
    if [ $((now - last)) -lt "$COOLDOWN_SECONDS" ]; then
        log "trigger ($reason) ignored: cooldown"
        return 0
    fi
    echo "$now" > "$LAST_TRIGGER_FILE"
    log "triggered by $reason"
    run_user_script
    reinstall_manager
    # Refresh the gallery baseline so the same picture does not retrigger.
    touch "$GALLERY_MARKER"
}

foreground_package() {
    dumpsys activity activities 2>/dev/null \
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

start_volume_watcher() {
    [ "$TRIGGER_VOLUME" = "1" ] || return 0
    rm -f "$VOLUME_EVENT_FILE"
    (
        getevent -l 2>/dev/null | while IFS= read -r line; do
            case "$line" in
                *KEY_VOLUMEUP*DOWN*)
                    [ "$VOLUME_KEY" = "down" ] || echo up > "$VOLUME_EVENT_FILE"
                    ;;
                *KEY_VOLUMEDOWN*DOWN*)
                    [ "$VOLUME_KEY" = "up" ] || echo down > "$VOLUME_EVENT_FILE"
                    ;;
            esac
        done
    ) &
    echo $! > "$BASE_DIR/.volume_watcher.pid"
}

main() {
    mkdir -p "$BASE_DIR"
    if [ "$ENABLED" != "1" ]; then
        log "listener disabled in config, exiting"
        exit 0
    fi
    echo $$ > "$PID_FILE"
    touch "$GALLERY_MARKER"
    log "listener started (pid=$$ volume=$TRIGGER_VOLUME foreground=$TRIGGER_FOREGROUND gallery=$TRIGGER_GALLERY)"
    start_volume_watcher
    was_foreground=0
    while true; do
        # Reload config so toggling the feature off stops the listener.
        # shellcheck disable=SC1090
        [ -f "$CONFIG_FILE" ] && . "$CONFIG_FILE"
        if [ "$ENABLED" != "1" ]; then
            log "listener disabled, exiting"
            break
        fi
        if [ -f "$VOLUME_EVENT_FILE" ]; then
            rm -f "$VOLUME_EVENT_FILE"
            on_trigger "volume-key"
        fi
        if [ "$TRIGGER_FOREGROUND" = "1" ] && [ -n "$TARGET_PACKAGE" ]; then
            if [ "$(foreground_package)" = "$TARGET_PACKAGE" ]; then
                if [ "$was_foreground" = "0" ]; then
                    was_foreground=1
                    on_trigger "foreground:$TARGET_PACKAGE"
                fi
            else
                was_foreground=0
            fi
        fi
        if [ "$TRIGGER_GALLERY" = "1" ] && gallery_has_new_image; then
            on_trigger "gallery-new-image"
        fi
        sleep "$POLL_SECONDS"
    done
    rm -f "$PID_FILE"
}

# Allow `listener.sh reinstall` for a manual one-shot reinstall.
if [ "$1" = "reinstall" ]; then
    mkdir -p "$BASE_DIR"
    on_trigger "manual"
    exit $?
fi

main
