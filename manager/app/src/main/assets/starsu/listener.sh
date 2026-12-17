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
# Written right before uninstalling the manager, cleared only after a
# verified reinstall. If the worker is killed by the uninstall itself
# (device #69/#70: auto-uninstall worked, auto-reinstall never
# happened and no install evidence was ever written), the listener
# main loop, a rescue process and the boot script all watch this flag
# and finish the reinstall independently.
# Format: "<epoch> armed|uninstalled". The phase matters (device #71:
# rescue was spawned BEFORE the uninstall, saw the manager still
# present with a pending flag, cleared the flag and exited -- then
# the worker died in the uninstall and nobody was left to reinstall).
# "armed" = uninstall not done yet, manager present is EXPECTED and
# must not clear the flag; "uninstalled" = manager really gone once,
# manager present again means the reinstall finished.
PENDING_FILE="$STATE_DIR/.reinstall_pending"
HEARTBEAT_FILE="$STATE_DIR/.worker_heartbeat"

# __STARSU_CONFIG__
VOLUME_PRESS_COUNT="${VOLUME_PRESS_COUNT:-1}"
VOLUME_PRESS_WINDOW_MS="${VOLUME_PRESS_WINDOW_MS:-1500}"
VOLUME_LONG_PRESS_SECONDS="${VOLUME_LONG_PRESS_SECONDS:-0}"
TRIGGER_DELAY_SECONDS="${TRIGGER_DELAY_SECONDS:-0}"
CONDITION_MODE="${CONDITION_MODE:-any}"
COOLDOWN_SECONDS="${COOLDOWN_SECONDS:-60}"
VOLUME_KEY="${VOLUME_KEY:-both}"
TRIGGER_VOLUME="${TRIGGER_VOLUME:-0}"
TRIGGER_FOREGROUND="${TRIGGER_FOREGROUND:-0}"
TRIGGER_GALLERY="${TRIGGER_GALLERY:-0}"
ACTION_CHAIN="${ACTION_CHAIN:-$TRIGGER_ACTION}"
CONTACT_NAME="${CONTACT_NAME:-}"
STARSU_DEPLOY_ID="${STARSU_DEPLOY_ID:-unknown}"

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
    # Append only. The old tail+mv trim raced between the watcher
    # subshell, main loop and worker (all share $$ in subshells, so
    # the same tmp name): lines appended to the old inode during a
    # mv were lost, which can hide triggered/worker evidence.
    printf '%s %s\n' "$(now_epoch)" "$1" >> "$STATUS_FILE" 2>/dev/null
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
# One pm install attempt; echoes pm's own output (Success / Failure
# [INSTALL_FAILED_...]) so a failed auto-reinstall leaves evidence in
# the status file instead of a silent worker-failed (device #69:
# auto-uninstall worked, auto-reinstall never happened, no reason).
pm_install_once() {
    _method="$1"; shift
    case "$_method" in
        su)
            if [ "$#" -gt 1 ]; then
                su -c "pm install-multiple -r -d -g --user 0 $*" </dev/null 2>&1
            else
                su -c "pm install -r -d -g --user 0 '$1'" </dev/null 2>&1
            fi
            ;;
        cmd)
            if [ "$#" -gt 1 ]; then
                cmd package install-multiple -r -d -g --user 0 "$@" </dev/null 2>&1
            else
                cmd package install -r -d -g --user 0 "$1" </dev/null 2>&1
            fi
            ;;
        stream)
            cat "$1" | pm install -r -d -g --user 0 -S "$(wc -c < "$1")" 2>&1
            ;;
        plain)
            # No -g: some ROMs reject install+grant-all from a root
            # shell even though a plain install works.
            if [ "$#" -gt 1 ]; then
                pm install-multiple -r -d --user 0 "$@" </dev/null 2>&1
            else
                pm install -r -d --user 0 "$1" </dev/null 2>&1
            fi
            ;;
        session)
            # PackageInstaller session: system_server holds the
            # session, so it survives even if this shell is killed
            # mid-commit.
            _sid_out="$(pm install-create -r -d -g --user 0 </dev/null 2>&1)"
            _sid="$(printf '%s' "$_sid_out" | sed -n 's/.*\[\([0-9][0-9]*\)\].*/\1/p' | head -n 1)"
            if [ -z "$_sid" ]; then
                printf '%s\n' "$_sid_out"
                return 1
            fi
            _idx=0
            for _apk in "$@"; do
                if ! pm install-write -S "$(wc -c < "$_apk")" "$_sid" "split$_idx.apk" "$_apk" </dev/null 2>&1; then
                    pm install-abandon "$_sid" </dev/null >/dev/null 2>&1
                    return 1
                fi
                _idx=$((_idx + 1))
            done
            pm install-commit "$_sid" </dev/null 2>&1
            ;;
        *)
            if [ "$#" -gt 1 ]; then
                pm install-multiple -r -d -g --user 0 "$@" </dev/null 2>&1
            else
                pm install -r -d -g --user 0 "$1" </dev/null 2>&1
            fi
            ;;
    esac
}

# End-state check: package path present AND a uid line in
# packages.list (pm path alone can lag behind a half-finished
# install/uninstall on some ROMs).
manager_installed_uid() {
    [ -n "$(with_timeout 5 pm path "$MANAGER_PACKAGE" 2>/dev/null)" ] || return 1
    _uid="$(awk -v p="$MANAGER_PACKAGE" '$1 == p { print $2; exit }' /data/system/packages.list 2>/dev/null)"
    case "$_uid" in ''|*[!0-9]*) return 1 ;; esac
    printf '%s' "$_uid"
}

install_manager_apk() {
    _prefix="${1:-reinstall}"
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
    chmod 755 "$STATE_DIR" "$stage_dir" 2>/dev/null
    chmod 644 "$stage_dir"/*.apk 2>/dev/null
    # system_server reads the staged APK by path: the stage dir must
    # carry a label it can read (shell_data_file under /data/local/tmp),
    # not the root-only label inherited from the deploy dir.
    restorecon -R "$stage_dir" >/dev/null 2>&1
    chcon -R u:object_r:shell_data_file:s0 "$stage_dir" >/dev/null 2>&1
    # Let PackageManager settle after the uninstall before installing.
    sleep 2
    for method in su pm cmd plain session stream; do
        [ "$method" = "stream" ] && [ "$#" -gt 1 ] && continue
        # No with_timeout here: external timeout cannot run a shell function.
        out="$(pm_install_once "$method" "$@")"
        # Verify by end state: package present with a real uid.
        if manager_installed_uid >/dev/null; then
            record_status "$_prefix-install-ok method=$method"
            rm -rf "$stage_dir"
            return 0
        fi
        first_line="$(printf '%s' "$out" | head -n 1 | cut -c1-120)"
        record_status "$_prefix-install-failed method=$method ${first_line:-no-output}"
        sleep 2
    done
    rm -rf "$stage_dir"
    return 1
}

# The kernel pkg observer watches /data/system for FS_CREATE|FS_MOVE
# on packages.list only (kernel/manager/pkg_observer.c MASK_SYSTEM);
# touch (FS_ATTRIB) never triggers a throne rescan, which is why the
# old touch-based recovery did nothing on device (#70: manager back
# but no root, even after reboot the scan must re-crown by signature).
# Real trigger from shell: atomically rename a byte-identical copy
# over packages.list (FS_MOVE), preserving owner/mode/SELinux label
# and verifying the content hash is unchanged before and after.
trigger_throne_rescan() {
    pl="/data/system/packages.list"
    [ -f "$pl" ] || return 1
    before="$(sha256sum "$pl" 2>/dev/null | awk '{print $1}')"
    [ -n "$before" ] || return 1
    owner="$(stat -c %u:%g "$pl" 2>/dev/null)"
    mode="$(stat -c %a "$pl" 2>/dev/null)"
    label="$(stat -c %C "$pl" 2>/dev/null)"
    case "$label" in ''|'?'*) label="$(ls -Zd "$pl" 2>/dev/null | awk '{print $1}')" ;; esac
    tmp="/data/system/.packages.list.starsu.$$"
    rm -f "$tmp"
    cp "$pl" "$tmp" 2>/dev/null || return 1
    [ -n "$owner" ] && chown "$owner" "$tmp" 2>/dev/null
    [ -n "$mode" ] && chmod "$mode" "$tmp" 2>/dev/null
    case "$label" in u:object_r:*) chcon "$label" "$tmp" 2>/dev/null ;; esac
    if [ "$(sha256sum "$tmp" 2>/dev/null | awk '{print $1}')" != "$before" ]; then
        rm -f "$tmp"
        record_status "reinstall-root-recovery rename-abort content-mismatch"
        return 1
    fi
    mv -f "$tmp" "$pl" 2>/dev/null || { rm -f "$tmp"; return 1; }
    if [ "$(sha256sum "$pl" 2>/dev/null | awk '{print $1}')" != "$before" ]; then
        record_status "reinstall-root-recovery rename-content-changed"
        return 1
    fi
    return 0
}

# After reinstall the manager has a NEW uid. The kernel throne tracker
# must rescan packages to recognise the new uid as manager (signature
# match); a stale/invalidated manager appid leaves the reinstalled
# manager with no root (device #69/#70). Trigger the rescan with the
# atomic rename above (repeated, the first scan can race the install
# commit), make sure the package is enabled/unhidden, fix data
# labels, and record uid + ksud + trigger result as evidence.
post_install_root_recovery() {
    pm enable "$MANAGER_PACKAGE" >/dev/null 2>&1
    pm unhide "$MANAGER_PACKAGE" >/dev/null 2>&1
    uid="$(manager_installed_uid 2>/dev/null)"
    if [ -n "$uid" ]; then
        chown -R "$uid:$uid" "/data/data/$MANAGER_PACKAGE" 2>/dev/null
    fi
    restorecon -R "/data/data/$MANAGER_PACKAGE" >/dev/null 2>&1
    ksud_state="missing"
    for k in /data/adb/ksu/bin/ksud /data/adb/ksud; do
        [ -x "$k" ] && ksud_state="$k" && break
    done
    trigger_state="rename-failed"
    round=1
    while [ "$round" -le 3 ]; do
        if trigger_throne_rescan; then
            trigger_state="rename-ok"
        fi
        sleep 2
        round=$((round + 1))
    done
    record_status "reinstall-root-recovery uid=${uid:-unknown} ksud=$ksud_state trigger=$trigger_state"
}

# Pre-uninstall precheck: NEVER uninstall unless the reinstall path
# is proven usable right now (device #69/#70 uninstalled fine and
# then could not reinstall). Proves: APK present+hash ok, staging
# copy readable with system-readable label, PackageManager answers,
# a PackageInstaller session can be created+abandoned with the same
# flags the real install uses, and /data has room. Any failure
# aborts BEFORE uninstall with the reason in status.
precheck_reinstall() {
    if [ ! -s "$BASE_DIR/manager.apk" ]; then
        record_status "reinstall-precheck-failed no-apk"
        return 1
    fi
    if ! verify_sha256 "$BASE_DIR/manager.apk"; then
        record_status "reinstall-precheck-failed apk-sha256-mismatch"
        return 1
    fi
    if [ -z "$(with_timeout 5 pm path android 2>/dev/null)" ]; then
        record_status "reinstall-precheck-failed pm-unresponsive"
        return 1
    fi
    stage_dir="$STATE_DIR/install"
    rm -rf "$stage_dir"
    if ! mkdir -p "$stage_dir" || ! cp -f "$BASE_DIR/manager.apk" "$stage_dir/manager.apk"; then
        record_status "reinstall-precheck-failed stage-copy"
        return 1
    fi
    chmod 755 "$STATE_DIR" "$stage_dir" 2>/dev/null
    chmod 644 "$stage_dir/manager.apk" 2>/dev/null
    restorecon -R "$stage_dir" >/dev/null 2>&1
    chcon -R u:object_r:shell_data_file:s0 "$stage_dir" >/dev/null 2>&1
    if [ ! -r "$stage_dir/manager.apk" ]; then
        record_status "reinstall-precheck-failed stage-unreadable"
        return 1
    fi
    sid_out="$(with_timeout 10 pm install-create -r -d -g --user 0 </dev/null 2>&1)"
    sid="$(printf '%s' "$sid_out" | sed -n 's/.*\[\([0-9][0-9]*\)\].*/\1/p' | head -n 1)"
    if [ -z "$sid" ]; then
        first_line="$(printf '%s' "$sid_out" | head -n 1 | cut -c1-120)"
        record_status "reinstall-precheck-failed session-create ${first_line:-no-output}"
        return 1
    fi
    pm install-abandon "$sid" </dev/null >/dev/null 2>&1
    apk_kb=$(( $(wc -c < "$BASE_DIR/manager.apk") / 1024 + 1 ))
    avail_kb="$(df -k /data 2>/dev/null | awk 'NR==2 {print $4}')"
    case "$avail_kb" in ''|*[!0-9]*) avail_kb=0 ;; esac
    if [ "$avail_kb" -gt 0 ] && [ "$avail_kb" -lt $((apk_kb * 2)) ]; then
        record_status "reinstall-precheck-failed low-space avail=${avail_kb}kb need=$((apk_kb * 2))kb"
        return 1
    fi
    record_status "reinstall-precheck-ok session=ok stage=ok avail=${avail_kb}kb"
    return 0
}

# Worker heartbeat: rescue only takes over when this goes stale, so
# a live worker is never fought over the install.
start_heartbeat() {
    (
        exec </dev/null
        while kill -0 $$ 2>/dev/null; do
            printf '%s %s\n' "$(now_epoch)" "$$" > "$HEARTBEAT_FILE" 2>/dev/null
            sleep 2
        done
    ) &
    HEARTBEAT_PID=$!
}

stop_heartbeat() {
    [ -n "$HEARTBEAT_PID" ] && kill "$HEARTBEAT_PID" 2>/dev/null
    HEARTBEAT_PID=""
    rm -f "$HEARTBEAT_FILE"
}

spawn_rescue() {
    case "$0" in
        /*) self_path="$0" ;;
        *) self_path="$BASE_DIR/$(basename "$0")" ;;
    esac
    if command -v setsid >/dev/null 2>&1; then
        STARSU_DETACHED=1 setsid sh "$self_path" __rescue </dev/null >/dev/null 2>&1 &
    else
        STARSU_DETACHED=1 nohup sh "$self_path" __rescue </dev/null >/dev/null 2>&1 &
    fi
}

launch_manager() {
    su -c "monkey -p '$MANAGER_PACKAGE' -c android.intent.category.LAUNCHER 1 --pct-syskeys 0 --pct-nav 0" </dev/null >/dev/null 2>&1 || \
        monkey -p "$MANAGER_PACKAGE" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || \
        am start -n "$MANAGER_PACKAGE/me.weishu.kernelsu.ui.MainActivity" >/dev/null 2>&1
}

pending_ts() {
    _pts="$(awk '{print $1}' "$PENDING_FILE" 2>/dev/null)"
    case "$_pts" in ''|*[!0-9]*) _pts=0 ;; esac
    printf '%s' "$_pts"
}

# Legacy pending files (build <= #71) hold only a timestamp; treat
# them as "uninstalled" so an old flag still gets rescued.
pending_phase() {
    _pph="$(awk '{print $2}' "$PENDING_FILE" 2>/dev/null)"
    case "$_pph" in armed|uninstalled) printf '%s' "$_pph" ;; *) printf 'uninstalled' ;; esac
}

write_pending() {
    printf '%s %s\n' "$(now_epoch)" "$1" > "$PENDING_FILE"
}

# Rescue watchdog: independent detached process (own session, ignores
# HUP/TERM/INT, NOT parasitic on any other app). Spawned before the
# uninstall and also by the listener main loop / boot restart when a
# pending flag is found. If the worker is killed by the uninstall
# itself, rescue notices pending + manager missing + stale heartbeat
# and finishes the install itself; the mkdir lock (dead-holder
# reclaim) keeps it from double-running with a live worker.
rescue_main() {
    trap '' HUP TERM INT
    mkdir -p "$STATE_DIR"
    record_status "rescue-started pid=$$"
    deadline=$(($(now_epoch) + 900))
    waiting_logged=0
    while [ "$(now_epoch)" -lt "$deadline" ]; do
        if [ ! -f "$PENDING_FILE" ]; then
            return 0
        fi
        pending_ts="$(pending_ts)"
        phase="$(pending_phase)"
        hb_ts=0
        hb_pid=""
        if [ -f "$HEARTBEAT_FILE" ]; then
            set -- $(cat "$HEARTBEAT_FILE" 2>/dev/null)
            hb_ts="${1:-0}"
            hb_pid="${2:-}"
            case "$hb_ts" in ''|*[!0-9]*) hb_ts=0 ;; esac
        fi
        now_r="$(now_epoch)"
        worker_alive=0
        case "$hb_pid" in
            ''|*[!0-9]*) ;;
            *) kill -0 "$hb_pid" 2>/dev/null && worker_alive=1 ;;
        esac
        if uid="$(manager_installed_uid 2>/dev/null)"; then
            if [ "$phase" = "uninstalled" ]; then
                # Manager is back after really being gone; worker
                # (or a manual install) did it. Clear pending and
                # re-trigger root recovery in case the worker died
                # right after installing.
                rm -f "$PENDING_FILE"
                record_status "rescue-manager-present uid=$uid"
                post_install_root_recovery
                return 0
            fi
            # Phase "armed": the uninstall has not happened yet, so
            # the manager being present is expected. NEVER clear
            # pending or exit here (device #71: rescue exited before
            # the uninstall, worker died in it, nobody reinstalled).
            # Only give up if the worker is provably dead before
            # uninstalling -- then nothing needs reinstalling.
            if [ $((now_r - pending_ts)) -ge 10 ] \
                && { [ "$worker_alive" = "0" ] || [ $((now_r - hb_ts)) -gt 25 ]; }; then
                rm -f "$PENDING_FILE"
                record_status "rescue-aborted-before-uninstall worker_alive=$worker_alive"
                return 0
            fi
            if [ "$waiting_logged" = "0" ]; then
                record_status "rescue-waiting-uninstall worker_alive=$worker_alive"
                waiting_logged=1
            fi
            sleep 2
            continue
        fi
        # Give a live worker room: only take over when the heartbeat
        # is stale (>25s) or its pid is dead, and pending is not
        # brand new.
        if [ $((now_r - pending_ts)) -ge 10 ] \
            && { [ "$worker_alive" = "0" ] || [ $((now_r - hb_ts)) -gt 25 ]; }; then
            record_status "rescue-installing pending_age=$((now_r - pending_ts))s hb_age=$((now_r - hb_ts))s worker_alive=$worker_alive"
            if acquire_reinstall_lock; then
                # Another rescue/worker may have finished while we
                # waited for the lock: recheck before installing.
                if manager_installed_uid >/dev/null 2>&1 || [ ! -f "$PENDING_FILE" ]; then
                    release_reinstall_lock
                    continue
                fi
                if prepare_apk && install_manager_apk rescue; then
                    restore_manager_data
                    record_status "rescue-restore-ok"
                    post_install_root_recovery
                    rm -f "$PENDING_FILE" "$STATE_DIR/.last_reinstall"
                    record_status "rescue-ok"
                    sleep 1
                    launch_manager
                    record_status "rescue-launched"
                    release_reinstall_lock
                    return 0
                fi
                record_status "rescue-install-failed retrying"
                release_reinstall_lock
            fi
            sleep 5
        fi
        sleep 2
    done
    record_status "rescue-timeout manager still missing"
    return 1
}

install_configured_apk() {
    if prepare_apk; then
        install_manager_apk
    fi
}

# Reinstall lock: atomic mkdir lock carrying holder pid + timestamp.
# Device #68: triggered -> worker-started -> reinstall-lock-busy ->
# worker-failed. The old flock path failed instantly with no holder
# info, no wait and no stale reclaim visible in status. Now: wait and
# retry for up to 30s (a previous worker may legitimately still be
# finishing), reclaim immediately when the holder pid is dead, and
# reclaim when the lock is older than 180s or from the future (a real
# uninstall+reinstall cycle finishes well inside that).
lock_holder_stale() {
    lock_pid="$(cat "$LOCK_DIR/pid" 2>/dev/null)"
    lock_ts="$(cat "$LOCK_DIR/ts" 2>/dev/null)"
    case "$lock_ts" in ''|*[!0-9]*) lock_ts=0 ;; esac
    now_l="$(now_epoch)"
    if [ "$lock_ts" -gt "$now_l" ]; then return 0; fi
    if [ "$lock_ts" -gt 0 ] && [ $((now_l - lock_ts)) -gt 180 ]; then return 0; fi
    case "$lock_pid" in
        ''|*[!0-9]*) [ "$lock_ts" -eq 0 ] && return 0 || return 1 ;;
        *) kill -0 "$lock_pid" 2>/dev/null || return 0 ;;
    esac
    return 1
}

acquire_reinstall_lock() {
    mkdir -p "$STATE_DIR"
    # Legacy flock file from older builds: its holder may still hold
    # the old flock on the unlinked inode, but the mkdir lock below is
    # now the only lock, so the file itself is just residue.
    rm -f "$STATE_DIR/.reinstall.lockfile"
    waited=0
    while true; do
        if mkdir "$LOCK_DIR" 2>/dev/null; then
            echo $$ > "$LOCK_DIR/pid"
            now_epoch > "$LOCK_DIR/ts"
            [ "$waited" -gt 0 ] && record_status "reinstall-lock-acquired waited=${waited}s"
            return 0
        fi
        if lock_holder_stale; then
            record_status "reinstall-lock-reclaimed pid=$(cat "$LOCK_DIR/pid" 2>/dev/null) ts=$(cat "$LOCK_DIR/ts" 2>/dev/null)"
            rm -rf "$LOCK_DIR"
            continue
        fi
        if [ "$waited" -ge 30 ]; then
            record_status "reinstall-lock-busy holder=$(cat "$LOCK_DIR/pid" 2>/dev/null) waited=${waited}s"
            return 1
        fi
        [ "$waited" -eq 0 ] && record_status "reinstall-lock-wait holder=$(cat "$LOCK_DIR/pid" 2>/dev/null)"
        sleep 1
        waited=$((waited + 1))
    done
}

release_reinstall_lock() {
    # Only release our own lock, never a successor's.
    if [ "$(cat "$LOCK_DIR/pid" 2>/dev/null)" = "$$" ]; then
        rm -rf "$LOCK_DIR"
    fi
}

# Unified stale-state cleanup, run on listener start (redeploy and
# toggle go through apply(), which clears the same files in the
# manager): cooldown, guard and lock residue from earlier builds or
# a killed worker must never block the first trigger of a fresh
# listener. Status evidence (.trigger_status) is kept. A lock whose
# holder is still alive and fresh is kept, so a worker mid-reinstall
# is never double-run by a redeploy.
clear_stale_state() {
    rm -f "$LAST_TRIGGER_FILE" "$STATE_DIR/.last_reinstall" \
        "$STATE_DIR/.reinstall.lockfile" "$VOLUME_EVENT_FILE.read" \
        "$STATE_DIR/.watcher_first_event"
    if [ -d "$LOCK_DIR" ] && lock_holder_stale; then
        rm -rf "$LOCK_DIR"
    fi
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
    # Future/stale guard timestamp must not block reinstall forever.
    [ "$last_reinstall" -gt "$(now_epoch)" ] && last_reinstall=0
    # Guard is only *checked* here. It is written below, right before
    # the uninstall actually starts, so a blocked/failed attempt can
    # never refresh it and block the next real trigger (device #67:
    # triggered -> reinstall-guard-15s -> worker-failed, never
    # uninstalled). A future timestamp is expired above.
    if [ "$last_reinstall" -gt 0 ] && [ $(($(now_epoch) - last_reinstall)) -lt 15 ]; then
        record_status "reinstall-guard-15s remaining=$((15 - ($(now_epoch) - last_reinstall)))s"
        return 1
    fi
    if ! acquire_reinstall_lock; then
        log "reinstall already in progress, skipping"
        return 1
    fi

    if ! prepare_apk; then
        record_status "reinstall-no-apk"
        log "no apk available in $BASE_DIR, aborting reinstall"
        release_reinstall_lock
        return 1
    fi
    if ! verify_sha256 "$BASE_DIR/manager.apk"; then
        record_status "reinstall-apk-sha256-mismatch"
        log "deployed apk failed verification, aborting reinstall"
        release_reinstall_lock
        return 1
    fi

    # Prove the reinstall path works BEFORE uninstalling anything.
    if ! precheck_reinstall; then
        release_reinstall_lock
        return 1
    fi
    backup_manager_data
    record_status "reinstall-backup-ok"
    # Truly starting uninstall+reinstall now: arm the 15s guard,
    # write the pending flag and spawn the independent rescue
    # watchdog BEFORE uninstall, so even if this worker is killed
    # by the uninstall itself the manager still gets reinstalled.
    echo "$(now_epoch)" > "$STATE_DIR/.last_reinstall"
    write_pending armed
    start_heartbeat
    spawn_rescue
    record_status "reinstall-pending-armed rescue=spawned"
    record_status "reinstall-uninstalling"
    log "uninstalling $MANAGER_PACKAGE"
    if ! uninstall_manager_verified; then
        rm -f "$STATE_DIR/.last_reinstall" "$PENDING_FILE"
        stop_heartbeat
        release_reinstall_lock
        return 1
    fi
    record_status "uninstall-ok"
    # Manager really gone now: flip the phase so rescue/main-loop
    # know a present manager later means "reinstall finished", and
    # spawn a second rescue in case the first was killed with us.
    write_pending uninstalled
    spawn_rescue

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
        record_status "reinstall-restore-ok"
        post_install_root_recovery
        rm -f "$PENDING_FILE"
        record_status "reinstall-ok"
        log "reinstall ok, launching manager"
        sleep 1
        launch_manager
        record_status "reinstall-launched"
        stop_heartbeat
        release_reinstall_lock
    else
        record_status "reinstall-install-failed rescue-will-retry"
        log "ERROR: manager not installed after reinstall attempt"
        # Keep PENDING_FILE: rescue watchdog keeps retrying the
        # install independently. Clear only the guard.
        rm -f "$STATE_DIR/.last_reinstall"
        stop_heartbeat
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
    # A timestamp in the future (clock skew / stale file from another
    # boot) must never block triggering forever: treat it as expired.
    if [ "$last" -gt "$now" ]; then
        last=0
        rm -f "$LAST_TRIGGER_FILE"
    fi
    elapsed=$((now - last))
    if [ "$last" -gt 0 ] && [ "$elapsed" -lt "$COOLDOWN_SECONDS" ]; then
        remaining=$((COOLDOWN_SECONDS - elapsed))
        log "trigger ($reason) ignored: cooldown ${remaining}s left"
        record_status "cooldown $reason remaining=${remaining}s"
        return 0
    fi
    # Cooldown is written ONLY here: after contact/filter/condition
    # checks passed and right before the worker spawns. A detected
    # press blocked by any earlier gate never starts the cooldown.
    record_status "triggered $reason"
    log "triggered by $reason chain=$ACTION_CHAIN delay=$TRIGGER_DELAY_SECONDS"
    # Always run in a detached worker session so uninstall/install and
    # delayed actions survive AMS killing the manager process group.
    if spawn_worker chain; then
        echo "$now" > "$LAST_TRIGGER_FILE"
    else
        record_status "worker-spawn-failed $reason"
        return 0
    fi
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
        *KEY_VOLUMEUP*DOWN*) ev_key="up"; ev_kind="down" ;;
        *KEY_VOLUMEUP*UP*) ev_key="up"; ev_kind="up" ;;
        *KEY_VOLUMEDOWN*DOWN*) ev_key="down"; ev_kind="down" ;;
        *KEY_VOLUMEDOWN*UP*) ev_key="down"; ev_kind="up" ;;
        *)
            return 0 ;;
    esac
    if [ "$VOLUME_KEY" = "both" ] || [ "$VOLUME_KEY" = "$ev_key" ]; then
        echo "$ev_key $ts $ev_kind" >> "$VOLUME_EVENT_FILE"
    elif [ "$ev_kind" = "down" ]; then
        # Never silently swallow a press: #66 device screenshot had
        # watcher-first-event KEY_VOLUMEDOWN and then nothing at
        # all, indistinguishable from a dead listener.
        record_status "key-filtered $ev_key (key filter $VOLUME_KEY)"
    fi
    if [ ! -f "$STATE_DIR/.watcher_first_event" ]; then
        : > "$STATE_DIR/.watcher_first_event" 2>/dev/null
        record_status "watcher-first-event $line"
    fi
}

start_volume_watcher() {
    [ "$TRIGGER_VOLUME" = "1" ] || return 0
    # Do NOT rm VOLUME_EVENT_FILE here: watchdog restarts call this
    # again and would delete presses not yet consumed by the main
    # loop. main() truncates it once before the first start, and
    # the main loop consumes by byte offset.
    rm -f "$STATE_DIR/.watcher_first_event"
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
                    # Capture stderr: on the test device getevent on
                    # event1 exited immediately (#63 screenshot) and
                    # /dev/null hid why (permission/SELinux/args).
                    "$GETEVENT" -l "$dev" 2>"$STATE_DIR/.getevent_err" | while IFS= read -r line; do
                        parse_volume_line "$line"
                    done
                    # getevent died (or never started): say so in the
                    # status instead of silently looking "started",
                    # then restart it forever.
                    ge_err="$(head -1 "$STATE_DIR/.getevent_err" 2>/dev/null | cut -c1-80)"
                    record_status "watcher-getevent-exited $dev $ge_err"
                    sleepf 1
                done
            ) &
            # Third source, borrowed from the Xianhe watch.sh:
            # busybox `script -q -c` allocates a pty so getevent
            # line-flushes into a per-device file, consumed by byte
            # offset. Runs in parallel with the pipe reader and the
            # raw evdev reader; duplicates are deduped in the main
            # loop. (Xianhe's xh_hide su/ADB tricks are NOT used.)
            (
                evlog="$STATE_DIR/.ev_$(basename "$dev").log"
                : > "$evlog" 2>/dev/null
                (
                    while true; do
                        if have_bb; then
                            "$BB" script -q -c "$GETEVENT -l $dev" /dev/null >> "$evlog" 2>/dev/null
                        else
                            "$GETEVENT" -l "$dev" >> "$evlog" 2>/dev/null
                        fi
                        sleepf 1
                    done
                ) &
                ev_off=0
                while true; do
                    ev_size="$(wc -c < "$evlog" 2>/dev/null)"
                    case "$ev_size" in ''|*[!0-9]*) ev_size=0 ;; esac
                    if [ "$ev_size" -lt "$ev_off" ]; then ev_off=0; fi
                    if [ "$ev_size" -gt "$ev_off" ]; then
                        chunk="$(tail -c +$((ev_off + 1)) "$evlog" 2>/dev/null)"
                        # Only consume complete lines; keep a partial
                        # tail for the next round.
                        case "$chunk" in
                            *"
") ;;
                            *)
                                chunk="${chunk%
*}"
                                ;;
                        esac
                        if [ -n "$chunk" ]; then
                            ev_off=$((ev_off + ${#chunk} + 1))
                            printf '%s\n' "$chunk" > "$STATE_DIR/.ev_chunk.$$"
                            while IFS= read -r line; do
                                parse_volume_line "$line"
                            done < "$STATE_DIR/.ev_chunk.$$"
                            rm -f "$STATE_DIR/.ev_chunk.$$"
                        fi
                    fi
                    # Rotate at 1MB once fully consumed.
                    if [ "$ev_size" -gt 1048576 ] && [ "$ev_off" -ge "$ev_size" ]; then
                        : > "$evlog" 2>/dev/null
                        ev_off=0
                    fi
                    sleepf 0.2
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

# Side channel: poll EVERY audio stream, not just music+ring.
# #63 device evidence: status bar muted, side-channel music=60(cmd)
# ring=0(cmd), pressing volume produced no volume-level at all --
# with ring at 0 / silent, the keys move notification, system,
# alarm, accessibility or the ringer mode instead, or nothing the
# old two-stream watcher could see. So track all streams via cmd
# (music may report percent, others index -- change detection does
# not care) with settings volume_* fallback, every settings
# volume_* key (incl. _speaker variants) tracked separately, plus
# ringer mode / zen mode as a fallback signal. A background
# refresher writes "name value source" lines to SIDE_FILE; the
# main loop only reads that file, so a hung cmd can never block
# trigger handling.
# Stream list: name:stream_id:settings_key
SIDE_STREAMS="voice:0:volume_voice system:1:volume_system ring:2:volume_ring music:3:volume_music alarm:4:volume_alarm notification:5:volume_notification bt_sco:6:volume_bluetooth_sco enforced:7:volume_system_enforced dtmf:8:volume_dtmf tts:9:volume_tts accessibility:10:volume_accessibility assistant:11:volume_assistant"
# Extra settings-only keys tracked separately (speaker variants and
# friends): a change in any of them is also a volume-key press.
SIDE_EXTRA_KEYS="volume_music_speaker volume_ring_speaker volume_notification_speaker volume_alarm_speaker volume_system_speaker volume_voice_speaker volume_accessibility_speaker"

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

get_settings_value() {
    # $1=namespace $2=key ; echoes "<value> settings"
    v="$(with_timeout 2 settings get "$1" "$2" 2>/dev/null)"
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
            # Fetch everything in parallel: each call times out at
            # 2s, so the cycle stays ~2s worst case.
            for spec in $SIDE_STREAMS; do
                sname="${spec%%:*}"; rest="${spec#*:}"
                sid="${rest%%:*}"; skey="${rest#*:}"
                get_stream_volume "$sid" "$skey" > "$SIDE_FILE.$sname" 2>/dev/null &
            done
            for skey in $SIDE_EXTRA_KEYS; do
                get_settings_value system "$skey" > "$SIDE_FILE.x_$skey" 2>/dev/null &
            done
            get_settings_value global zen_mode > "$SIDE_FILE.zen" 2>/dev/null &
            get_settings_value system mode_ringer > "$SIDE_FILE.ringer" 2>/dev/null &
            wait
            : > "$SIDE_FILE.tmp"
            for spec in $SIDE_STREAMS; do
                sname="${spec%%:*}"
                set -- $(cat "$SIDE_FILE.$sname" 2>/dev/null)
                printf '%s %s %s\n' "$sname" "${1:--}" "${2:-none}" >> "$SIDE_FILE.tmp"
            done
            for skey in $SIDE_EXTRA_KEYS; do
                set -- $(cat "$SIDE_FILE.x_$skey" 2>/dev/null)
                printf 'x_%s %s %s\n' "$skey" "${1:--}" "${2:-none}" >> "$SIDE_FILE.tmp"
            done
            set -- $(cat "$SIDE_FILE.zen" 2>/dev/null)
            printf 'zen %s %s\n' "${1:--}" "${2:-none}" >> "$SIDE_FILE.tmp"
            set -- $(cat "$SIDE_FILE.ringer" 2>/dev/null)
            printf 'ringer %s %s\n' "${1:--}" "${2:-none}" >> "$SIDE_FILE.tmp"
            mv -f "$SIDE_FILE.tmp" "$SIDE_FILE" 2>/dev/null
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
    clear_stale_state
    : > "$VOLUME_EVENT_FILE" 2>/dev/null
    rm -f "$SIDE_FILE" "$STATE_DIR/.foreground_pkg" 2>/dev/null
    echo $$ > "$PID_FILE"
    record_status "listener-config pid=$$ key=$VOLUME_KEY press=$VOLUME_PRESS_COUNT window=${VOLUME_PRESS_WINDOW_MS}ms long=${VOLUME_LONG_PRESS_SECONDS}s mode=$CONDITION_MODE vol=$TRIGGER_VOLUME fg=$TRIGGER_FOREGROUND gallery=$TRIGGER_GALLERY cooldown=${COOLDOWN_SECONDS}s deploy=$STARSU_DEPLOY_ID"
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
    ev_file_off=0
    last_ev_key=""
    last_ev_kind=""
    last_ev_ts=0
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
        # Drain volume events by byte offset (append-only file).
        # The old mv+cat claim could lose a press whose append had
        # opened the file before the mv but wrote after the cat,
        # and the IFS newline loop is fragile in mksh. Offset
        # consumption (like the evlog reader) loses nothing and
        # keeps a partial tail line for the next round.
        if [ -f "$VOLUME_EVENT_FILE" ]; then
            ev_size="$(wc -c < "$VOLUME_EVENT_FILE" 2>/dev/null)"
            case "$ev_size" in ''|*[!0-9]*) ev_size=0 ;; esac
            if [ "$ev_size" -lt "$ev_file_off" ]; then ev_file_off=0; fi
            if [ "$ev_size" -gt "$ev_file_off" ]; then
                chunk="$(tail -c +$((ev_file_off + 1)) "$VOLUME_EVENT_FILE" 2>/dev/null)"
                case "$chunk" in
                    *"
") ;;
                    *) chunk="${chunk%
*}" ;;
                esac
                if [ -n "$chunk" ]; then
                    ev_file_off=$((ev_file_off + ${#chunk} + 1))
                    printf '%s\n' "$chunk" > "$STATE_DIR/.ev_drain.$$"
                    while IFS= read -r ev; do
                        set -- $ev
                        ev_key="$1"; ev_ts="$2"; ev_kind="$3"
                        case "$ev_ts" in ''|*[!0-9]*) ev_ts="$(now_ms)" ;; esac
                        # Three sources report the same physical
                        # press; drop identical key+kind within
                        # 350ms so counting is not doubled. The
                        # first press is never deduped: last_ev_ts
                        # starts at 0 and ev_ts is uptime ms.
                        if [ "$ev_key" = "$last_ev_key" ] && [ "$ev_kind" = "$last_ev_kind" ] \
                            && [ $((ev_ts - last_ev_ts)) -lt 350 ] && [ $((ev_ts - last_ev_ts)) -ge 0 ]; then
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
                                record_status "press-counted $ev_key $press_count/$VOLUME_PRESS_COUNT"
                                if [ "$press_count" -ge "$VOLUME_PRESS_COUNT" ]; then
                                    press_count=0
                                    volume_fired=1
                                fi
                            else
                                record_status "long-press-start $ev_key need=${VOLUME_LONG_PRESS_SECONDS}s"
                            fi
                        elif [ "$ev_kind" = "up" ]; then
                            if [ "$VOLUME_LONG_PRESS_SECONDS" -gt 0 ] 2>/dev/null; then
                                if [ "$down_since_ms" -gt 0 ] && [ $((ev_ts - down_since_ms)) -ge $((VOLUME_LONG_PRESS_SECONDS * 1000)) ]; then
                                    volume_fired=1
                                elif [ "$down_since_ms" -gt 0 ]; then
                                    record_status "long-press-too-short $ev_key held=$((ev_ts - down_since_ms))ms need=${VOLUME_LONG_PRESS_SECONDS}s"
                                fi
                            fi
                            down_since_ms=0
                        fi
                    done < "$STATE_DIR/.ev_drain.$$"
                    rm -f "$STATE_DIR/.ev_drain.$$"
                fi
            fi
            # Rotate once fully consumed and large.
            if [ "$ev_size" -gt 1048576 ] && [ "$ev_file_off" -ge "$ev_size" ]; then
                : > "$VOLUME_EVENT_FILE" 2>/dev/null
                ev_file_off=0
            fi
        fi
        # Long press still held: fire without waiting for release.
        if [ "$VOLUME_LONG_PRESS_SECONDS" -gt 0 ] 2>/dev/null && [ "$down_since_ms" -gt 0 ]; then
            if [ $(($(now_ms) - down_since_ms)) -ge $((VOLUME_LONG_PRESS_SECONDS * 1000)) ]; then
                down_since_ms=0
                volume_fired=1
            fi
        fi
        # Side channel: read the refresher's file (never call cmd
        # here). A change in ANY tracked stream/key, or in ringer/
        # zen mode, means a volume key was pressed even if
        # getevent/evdev delivered nothing. Click mode counts it
        # like a press (deduped against a getevent press of the
        # same direction within 1.5s). Long-press mode: repeated
        # same-direction changes spanning the long-press duration
        # fire once; a single click change never fires, and 800ms
        # without a change means the key was released.
        if [ "$TRIGGER_VOLUME" = "1" ] && [ -f "$SIDE_FILE" ]; then
            side_dir=""
            side_desc=""
            side_init=""
            while read -r sname sval ssrc; do
                case "$sname" in ''|*[!a-z0-9_]*) continue ;; esac
                case "$sval" in ''|*[!0-9]*) continue ;; esac
                side_init="$side_init $sname=$sval($ssrc)"
                eval "slast=\${side_last_$sname:-}"
                if [ -n "$slast" ] && [ "$sval" != "$slast" ]; then
                    # Direction: level up = volume up, except zen
                    # (more restrictive = volume down press).
                    if [ "$sval" -gt "$slast" ]; then sdir="up"; else sdir="down"; fi
                    [ "$sname" = "zen" ] && { [ "$sdir" = "up" ] && sdir="down" || sdir="up"; }
                    if [ -z "$side_dir" ]; then
                        side_dir="$sdir"
                        side_desc="$sname $slast->$sval"
                    else
                        side_desc="$side_desc $sname $slast->$sval"
                    fi
                fi
                eval "side_last_$sname=$sval"
            done < "$SIDE_FILE"
            if [ "$side_announced" = "0" ] && [ -n "$side_init" ]; then
                side_announced=1
                record_status "side-channel pid=$$$side_init"
            fi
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
            elif [ -n "$side_dir" ]; then
                record_status "volume-level-$side_dir $side_desc (key filter $VOLUME_KEY)"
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
            if [ "$volume_fired" = "1" ] && [ "$all_ok" != "1" ]; then
                record_status "condition-waiting mode=all vol_ok_until=$volume_ok_until fg=$foreground_now gallery_ok_until=$gallery_ok_until now=$now_s"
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
        # Pending-reinstall watchdog: if a previous worker died
        # mid-cycle (or the phone rebooted with the manager gone),
        # spawn rescue. Throttled to every ~5s; rescue itself is
        # idempotent via pending + lock + heartbeat checks.
        if [ $((loop_count % 25)) -eq 0 ] && [ -f "$PENDING_FILE" ]; then
            if manager_installed_uid >/dev/null 2>&1; then
                # Only clear once the manager was really gone and
                # came back. In "armed" phase it is still present
                # because the uninstall has not run yet; clearing
                # here orphaned the reinstall on device #71.
                if [ "$(pending_phase)" = "uninstalled" ]; then
                    rm -f "$PENDING_FILE"
                    record_status "pending-cleared manager-present"
                elif [ $((now_s - $(pending_ts))) -gt 120 ]; then
                    # Stale armed flag (e.g. reboot mid-cycle): let
                    # rescue decide -- it aborts if the worker is
                    # dead, waits if it is somehow still alive.
                    spawn_rescue
                fi
            else
                spawn_rescue
            fi
        fi
        if [ $((loop_count % 250)) -eq 0 ] && [ -f "$STATUS_FILE" ]; then
            tail -n 40 "$STATUS_FILE" > "$STATUS_FILE.trim" 2>/dev/null \
                && mv -f "$STATUS_FILE.trim" "$STATUS_FILE" 2>/dev/null
        fi
        sleepf 0.2
    done
}

# Rescue watchdog entry: independent of worker and listener.
if [ "$1" = "__rescue" ]; then
    rescue_main
    exit $?
fi

# Detached worker: performs the uninstall/install after a trigger.
if [ "$1" = "__worker" ]; then
    # Survive AMS process-group cleanup when the manager is uninstalled:
    # we are already in our own session (setsid), and ignoring HUP/TERM
    # covers ROMs that signal the whole tree anyway.
    trap '' HUP TERM INT
    mkdir -p "$STATE_DIR"
    case "$2" in
        chain)
            record_status "worker-started"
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
