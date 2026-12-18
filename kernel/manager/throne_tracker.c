#include "ksu.h"
#include "linux/cred.h"
#include "util.h"
#include <linux/err.h>
#include <linux/fs.h>
#include <linux/list.h>
#include <linux/mutex.h>
#include <linux/slab.h>
#include <linux/string.h>
#include <linux/types.h>
#include <linux/version.h>
#include <linux/workqueue.h>
#include <linux/jiffies.h>

#include "policy/allowlist.h"
#include "policy/uid_policy.h"
#include "manager/apk_sign.h"
#include "klog.h" // IWYU pragma: keep
#include "manager/dynamic_manager.h"
#include "manager/manager_identity.h"
#include "manager/throne_tracker.h"

uid_t ksu_manager_appid = KSU_INVALID_APPID;

void ksu_set_manager_appid(uid_t appid)
{
    bool changed;

    mutex_lock(&ksu_uid_policy_mutex);
    changed = ksu_manager_appid != appid;
    if (changed) {
        WRITE_ONCE(ksu_manager_appid, appid);
        ksu_uid_policy_changed();
    }
    mutex_unlock(&ksu_uid_policy_mutex);

    if (changed)
        ksu_uid_policy_notify();
}

#define SYSTEM_PACKAGES_LIST_PATH "/data/system/packages.list"

/*
 * StarSU: the throne is signature-based, so EVERY app signed with the
 * manager key is a crowning candidate and the last one scanned used
 * to win. On device another same-key app (different package) held
 * root while the reinstalled com.nblo.starsu got none, and no rescan
 * ever corrected it because a crowned uid still existed. Prefer the
 * real manager package whenever it is installed; other same-key apps
 * are only crowned when the preferred package is absent.
 */
/*
 * Hard-code the preferred package instead of trusting a build-time
 * KSU_MANAGER_PACKAGE define: the LKM workflow never passes one, and a
 * stray define naming another package would silently disable the
 * preference (device #72: same-key sibling kept root after reboot).
 */
#define KSU_MANAGER_PACKAGE "com.nblo.starsu"

struct uid_data {
    struct list_head list;
    u32 uid;
    char package[KSU_MAX_PACKAGE_NAME];
};

static bool uid_list_has_package(struct list_head *uid_data, const char *package)
{
    struct uid_data *np;

    list_for_each_entry (np, uid_data, list) {
        if (strncmp(np->package, package, KSU_MAX_PACKAGE_NAME) == 0)
            return true;
    }
    return false;
}

static const char *uid_list_package_of_appid(struct list_head *uid_data, uid_t appid)
{
    struct uid_data *np;

    list_for_each_entry (np, uid_data, list) {
        if (np->uid == appid)
            return np->package;
    }
    return NULL;
}

/*
 * Crown the package owning @apk. Returns true only when a uid was
 * actually recorded; @preferred (when non-NULL) reports whether the
 * package is the preferred manager. A trusted preferred APK whose
 * package is missing from packages.list must not stop the scan or be
 * reported as crowned (the old code did both, leaving nobody crowned
 * while believing the manager was found).
 */
static bool crown_manager(const char *apk, struct list_head *uid_data, bool *preferred,
                          const struct apk_sign_match *match)
{
    char pkg[KSU_MAX_PACKAGE_NAME];
    if (preferred)
        *preferred = false;
    if (get_pkg_from_apk_path(pkg, apk) < 0) {
        pr_err("Failed to get package name from apk path: %s\n", apk);
        return false;
    }
    if (preferred)
        *preferred = strncmp(pkg, KSU_MANAGER_PACKAGE, KSU_MAX_PACKAGE_NAME) == 0;

    pr_info("manager pkg: %s preferred=%d\n", pkg, preferred && *preferred);

    struct list_head *list = (struct list_head *)uid_data;
    struct uid_data *np;

    list_for_each_entry (np, list, list) {
        if (strncmp(np->package, pkg, KSU_MAX_PACKAGE_NAME) == 0) {
            pr_info("Crowning manager: %s(uid=%d)\n", pkg, np->uid);
            ksu_set_manager_appid(np->uid);
#ifdef CONFIG_KSU_DYNAMIC_MANAGER
            if (match && match->trusted)
                ksu_dynamic_manager_note_scanned(np->uid, match);
#endif
            return true;
        }
    }
    pr_warn("Trusted manager %s not in packages.list, not crowned\n", pkg);
    return false;
}

#ifdef CONFIG_KSU_DYNAMIC_MANAGER
static void note_candidate_manager(const char *apk, struct list_head *uid_data, const struct apk_sign_match *match)
{
    char pkg[KSU_MAX_PACKAGE_NAME];
    if (get_pkg_from_apk_path(pkg, apk) < 0) {
        pr_err("Failed to get package name from apk path: %s\n", apk);
        return;
    }

    struct list_head *list = (struct list_head *)uid_data;
    struct uid_data *np;

    list_for_each_entry (np, list, list) {
        if (strncmp(np->package, pkg, KSU_MAX_PACKAGE_NAME) == 0) {
            pr_info("Noting dynamic manager candidate: %s(uid=%d), name=%s\n", pkg, np->uid,
                    match->name ? match->name : "unknown");
            ksu_dynamic_manager_note_scanned(np->uid, match);
            break;
        }
    }
}
#endif // CONFIG_KSU_DYNAMIC_MANAGER

#define DATA_PATH_LEN 384 // 384 is enough for /data/app/<package>/base.apk

struct data_path {
    char dirpath[DATA_PATH_LEN];
    int depth;
    struct list_head list;
};

struct apk_path_hash {
    unsigned int hash;
    bool exists;
    struct list_head list;
};

static struct list_head apk_path_hash_list = LIST_HEAD_INIT(apk_path_hash_list);
static bool ksu_force_manager_scan;

/*
 * Drop every cached APK path hash so the next search_manager() scores all
 * candidates again instead of silently skipping them. Must be called with
 * throne_lock held: the list is walked by search_manager() as well.
 */
static void clear_apk_path_cache(void)
{
    struct apk_path_hash *pos, *n;

    list_for_each_entry_safe (pos, n, &apk_path_hash_list, list) {
        list_del(&pos->list);
        kfree(pos);
    }
}

/*
 * Serializes every manager scan. The forced path (ioctl/worker) and the
 * packages.list observer both traverse the shared apk_path_hash_list and the
 * force flag, so they must not run concurrently. The lock also makes the
 * forced-scan request atomic: it is set and consumed within one hold, so a
 * concurrent observer scan cannot clear a request that just arrived.
 */
static DEFINE_MUTEX(throne_lock);

struct my_dir_context {
    struct dir_context ctx;
    struct list_head *data_path_list;
    char *parent_dir;
    void *private_data;
    char *candidate_path;
    int depth;
    int *stop;
};
// https://docs.kernel.org/filesystems/porting.html
// filldir_t (readdir callbacks) calling conventions have changed. Instead of returning 0 or -E... it returns bool now. false means "no more" (as -E... used to) and true - "keep going" (as 0 in old calling conventions). Rationale: callers never looked at specific -E... values anyway. -> iterate_shared() instances require no changes at all, all filldir_t ones in the tree converted.
#if LINUX_VERSION_CODE >= KERNEL_VERSION(6, 1, 0)
#define FILLDIR_RETURN_TYPE bool
#define FILLDIR_ACTOR_CONTINUE true
#define FILLDIR_ACTOR_STOP false
#else
#define FILLDIR_RETURN_TYPE int
#define FILLDIR_ACTOR_CONTINUE 0
#define FILLDIR_ACTOR_STOP -EINVAL
#endif
extern bool is_manager_apk(char *path);
FILLDIR_RETURN_TYPE my_actor(struct dir_context *ctx, const char *name, int namelen, loff_t off, u64 ino,
                             unsigned int d_type)
{
    struct my_dir_context *my_ctx = container_of(ctx, struct my_dir_context, ctx);
    char dirpath[DATA_PATH_LEN];

    if (!my_ctx) {
        pr_err("Invalid context\n");
        return FILLDIR_ACTOR_STOP;
    }
    if (my_ctx->stop && *my_ctx->stop) {
        pr_info("Stop searching\n");
        return FILLDIR_ACTOR_STOP;
    }

    if (!strncmp(name, "..", namelen) || !strncmp(name, ".", namelen))
        return FILLDIR_ACTOR_CONTINUE; // Skip "." and ".."

    if (d_type == DT_DIR && namelen >= 8 && !strncmp(name, "vmdl", 4) && !strncmp(name + namelen - 4, ".tmp", 4)) {
        pr_info("Skipping directory: %.*s\n", namelen, name);
        return FILLDIR_ACTOR_CONTINUE; // Skip staging package
    }

    if (snprintf(dirpath, DATA_PATH_LEN, "%s/%.*s", my_ctx->parent_dir, namelen, name) >= DATA_PATH_LEN) {
        pr_err("Path too long: %s/%.*s\n", my_ctx->parent_dir, namelen, name);
        return FILLDIR_ACTOR_CONTINUE;
    }

    if ((d_type == DT_DIR || d_type == DT_UNKNOWN) && my_ctx->depth > 0 && (my_ctx->stop && !*my_ctx->stop) &&
        !(namelen == 8 && !memcmp(name, "base.apk", 8))) {
        struct data_path *data = kzalloc(sizeof(struct data_path), GFP_KERNEL);

        if (!data) {
            pr_err("Failed to allocate memory for %s\n", dirpath);
            return FILLDIR_ACTOR_CONTINUE;
        }

        strscpy(data->dirpath, dirpath, DATA_PATH_LEN);
        data->depth = my_ctx->depth - 1;
        list_add_tail(&data->list, my_ctx->data_path_list);
    } else if ((d_type == DT_REG || d_type == DT_UNKNOWN) && namelen == 8 && !memcmp(name, "base.apk", 8)) {
        /*
         * Do not score the apk here: match_apk_signature() opens the file, and
         * this callback runs from inside iterate_dir() with the directory lock
         * held, which can deadlock. Stash the path and let search_manager()
         * score it once the directory enumeration has returned.
         */
        if (my_ctx->candidate_path)
            strscpy(my_ctx->candidate_path, dirpath, DATA_PATH_LEN);
    }

    return FILLDIR_ACTOR_CONTINUE;
}

void search_manager(const char *path, int depth, struct list_head *uid_data)
{
    int i, stop = 0;
    struct list_head data_path_list;
    INIT_LIST_HEAD(&data_path_list);
    unsigned long data_app_magic = 0;

    // Initialize APK cache list
    struct apk_path_hash *pos, *n;
    list_for_each_entry (pos, &apk_path_hash_list, list) {
        pos->exists = false;
    }

    // First depth
    struct data_path data;
    strscpy(data.dirpath, path, DATA_PATH_LEN);
    data.depth = depth;
    list_add_tail(&data.list, &data_path_list);

    // Holds the base.apk path discovered in the current directory, if any
    char candidate_path[DATA_PATH_LEN];

    for (i = depth; i >= 0; i--) {
        struct data_path *pos, *n;

        list_for_each_entry_safe (pos, n, &data_path_list, list) {
            struct my_dir_context ctx = { .ctx.actor = my_actor,
                                          .data_path_list = &data_path_list,
                                          .parent_dir = pos->dirpath,
                                          .private_data = uid_data,
                                          .candidate_path = candidate_path,
                                          .depth = pos->depth,
                                          .stop = &stop };
            struct file *file;

            // destroy the buffer on every iteration
            candidate_path[0] = 0;

            if (!stop) {
                file = ksu_filp_open_nonotify(pos->dirpath, O_RDONLY | O_NOFOLLOW | O_NOATIME | O_DIRECTORY);
                if (IS_ERR(file)) {
                    pr_err("Failed to open directory: %s, err: %ld\n", pos->dirpath, PTR_ERR(file));
                    goto skip_iterate;
                }

                // grab magic on first folder, which is /data/app
                if (!data_app_magic) {
                    if (file->f_inode->i_sb->s_magic) {
                        data_app_magic = file->f_inode->i_sb->s_magic;
                        pr_info("%s: dir: %s got magic! 0x%lx\n", __func__, pos->dirpath, data_app_magic);
                    } else {
                        filp_close(file, NULL);
                        goto skip_iterate;
                    }
                }

                if (file->f_inode->i_sb->s_magic != data_app_magic) {
                    pr_info("%s: skip: %s magic: 0x%lx expected: 0x%lx\n", __func__, pos->dirpath,
                            file->f_inode->i_sb->s_magic, data_app_magic);
                    filp_close(file, NULL);
                    goto skip_iterate;
                }

                iterate_dir(file, &ctx.ctx);
                filp_close(file, NULL);
            }

            /*
             * Score the collected apk only after iterate_dir() returned and the
             * directory file has been closed. match_apk_signature() opens the
             * apk, which must not happen while the readdir callback still holds
             * the directory lock. Keep the existing cache and dynamic-manager
             * semantics, and keep scanning so other candidates are still found.
             */
            if (candidate_path[0]) {
                struct apk_path_hash *cpos, *cn;
                unsigned int hash = full_name_hash(NULL, candidate_path, strlen(candidate_path));
                bool cached = false;

                list_for_each_entry (cpos, &apk_path_hash_list, list) {
                    if (hash == cpos->hash) {
                        cpos->exists = true;
                        cached = true;
                        break;
                    }
                }

                if (!cached) {
                    struct apk_sign_match match = { .index = -1 };
                    bool matched = match_apk_signature(candidate_path, &match);
                    pr_info("Found new base.apk at path: %s, matched: %d, trusted: %d\n", candidate_path, matched,
                            matched && match.trusted);

                    if (matched && match.trusted && match.index >= 0) {
                        char cand_pkg[KSU_MAX_PACKAGE_NAME];
                        bool preferred = get_pkg_from_apk_path(cand_pkg, candidate_path) == 0 &&
                                         strncmp(cand_pkg, KSU_MANAGER_PACKAGE, KSU_MAX_PACKAGE_NAME) == 0;

                        if (!preferred && uid_list_has_package(uid_data, KSU_MANAGER_PACKAGE)) {
                            /*
                             * Same-key app, but the real manager is
                             * installed: never let scan order steal
                             * the throne from it. Do not cache the
                             * path either, so a later scan (preferred
                             * package gone) can still crown it.
                             */
                            pr_info("Skipping same-key non-manager %s, %s present\n", candidate_path,
                                    KSU_MANAGER_PACKAGE);
                        } else {
                            bool crowned_preferred = false;
                            bool crowned = crown_manager(candidate_path, uid_data, &crowned_preferred, &match);
                            if (crowned && crowned_preferred)
                                stop = 1;

                            if (crowned) {
                                // Manager found, clear APK cache list
                                list_for_each_entry_safe (cpos, cn, &apk_path_hash_list, list) {
                                    list_del(&cpos->list);
                                    kfree(cpos);
                                }
                            }
                            /*
                             * Not crowned (package missing from
                             * packages.list): leave the path uncached
                             * and keep scanning, so the next event can
                             * retry instead of hitting a stale cache.
                             */
                        }
                    } else {
#ifdef CONFIG_KSU_DYNAMIC_MANAGER
                        if (matched)
                            note_candidate_manager(candidate_path, uid_data, &match);
#endif // CONFIG_KSU_DYNAMIC_MANAGER
                        struct apk_path_hash *apk_data = kzalloc(sizeof(struct apk_path_hash), GFP_KERNEL);
                        if (!apk_data) {
                            pr_err("Failed to allocate apk_path_hash for %s\n", candidate_path);
                        } else {
                            apk_data->hash = hash;
                            apk_data->exists = true;
                            list_add_tail(&apk_data->list, &apk_path_hash_list);
                        }
                    }
                }
            }

        skip_iterate:
            list_del(&pos->list);
            if (pos != &data)
                kfree(pos);
        }
    }

    // Remove stale cached APK entries
    list_for_each_entry_safe (pos, n, &apk_path_hash_list, list) {
        if (!pos->exists) {
            list_del(&pos->list);
            kfree(pos);
        }
    }
}

static bool is_uid_exist(uid_t uid, char *package, void *data)
{
    struct list_head *list = (struct list_head *)data;
    struct uid_data *np;

    bool exist = false;
    list_for_each_entry (np, list, list) {
        if (np->uid == uid % PER_USER_RANGE && strncmp(np->package, package, KSU_MAX_PACKAGE_NAME) == 0) {
            exist = true;
            break;
        }
    }
    return exist;
}

static int read_package_uid(struct file *fp, loff_t line_start, loff_t line_end, struct list_head *uid_list)
{
    /* Keep the complete package and u32 UID, but ignore optional trailing fields. */
    char buf[KSU_MAX_PACKAGE_NAME + 12];
    size_t len = min_t(loff_t, line_end - line_start, sizeof(buf) - 1);
    ssize_t count = kernel_read(fp, buf, len, &line_start);
    struct uid_data *data;
    char *tmp, *package, *uid;
    u32 res;

    if (count < 0)
        return count;
    if ((size_t)count != len || !len || memchr(buf, '\0', len))
        return -EINVAL;
    buf[len] = '\0';

    tmp = buf;
    package = strsep(&tmp, " \t\r");
    while (tmp && (*tmp == ' ' || *tmp == '\t'))
        tmp++;
    uid = strsep(&tmp, " \t\r");
    /* A truncated prefix must contain the delimiter after the complete UID. */
    if (!package || !*package || strlen(package) >= KSU_MAX_PACKAGE_NAME || !uid || !*uid ||
        (!tmp && line_start < line_end) || kstrtou32(uid, 10, &res))
        return -EINVAL;

    data = kzalloc(sizeof(*data), GFP_KERNEL);
    if (!data)
        return -ENOMEM;
    data->uid = res;
    strscpy(data->package, package, sizeof(data->package));
    list_add_tail(&data->list, uid_list);
    return 0;
}

static void throne_retry_workfn(struct work_struct *work);
static DECLARE_DELAYED_WORK(throne_retry_work, throne_retry_workfn);
static int throne_retry_count;

static void do_track_throne(bool prune_only)
{
    const struct cred *old_cred = override_creds(ksu_cred);
    struct file *fp = filp_open(SYSTEM_PACKAGES_LIST_PATH, O_RDONLY, 0);
    if (IS_ERR(fp)) {
        pr_err("%s: open " SYSTEM_PACKAGES_LIST_PATH " failed: %ld\n", __func__, PTR_ERR(fp));
        goto out_revert_cred;
    }

    struct list_head uid_list;
    INIT_LIST_HEAD(&uid_list);

    char chr = 0;
    loff_t pos = 0;
    loff_t line_start = 0;
    bool parse_ok = true;
    for (;;) {
        ssize_t count = kernel_read(fp, &chr, sizeof(chr), &pos);
        if (count < 0) {
            parse_ok = false;
            break; // read error: the list is incomplete
        }
        if (count == 0 && pos == line_start)
            break; // normal EOF
        if (count > 0 && chr != '\n')
            continue;

        /* Do not read into the next record, including for two-field shared UIDs. */
        int rc = read_package_uid(fp, line_start, count > 0 ? pos - 1 : pos, &uid_list);
        if (rc) {
            /*
             * Skip one bad record instead of abandoning the whole
             * scan: a single long/odd system line used to leave the
             * preferred manager uncrowned across reboots (#73).
             * Only a read error (count < 0 above) is fatal.
             */
            pr_warn("update_uid: skipping invalid package record at offset %lld: %d\n",
                    (long long)line_start, rc);
        }
        line_start = pos;
        if (count == 0)
            break; // the final record need not end with a newline
    }
    filp_close(fp, 0);

    /*
     * A truncated parse (allocation or format error) yields an incomplete uid
     * list. Acting on it could revoke the fixed manager by mistake and prune
     * allowlist entries for apps that simply were not parsed yet, so bail out
     * and leave the previous state untouched.
     */
    if (!parse_ok) {
        pr_warn("%s: incomplete packages list, skipping manager check and prune\n", __func__);
        goto out;
    }

    // now update uid list
    struct uid_data *np;
    struct uid_data *n;

    if (prune_only)
        goto prune;

    // first, check if manager_uid exist!
    bool manager_exist = false;
    list_for_each_entry (np, &uid_list, list) {
        if (np->uid == ksu_get_manager_appid()) {
            manager_exist = true;
            break;
        }
    }

    /*
     * A crowned same-key app must not block the real manager: if the
     * preferred package is installed but the throne sits on another
     * package, rescan and re-crown. Without this the reinstalled
     * manager stayed rootless forever (device #69-#71) because the
     * crowned uid still existed and no search ever ran.
     */
    const char *crowned_pkg = manager_exist ? uid_list_package_of_appid(&uid_list, ksu_get_manager_appid()) : NULL;
    /*
     * Any holder that is not the preferred package forces a rescan,
     * even when the preferred package is momentarily absent from
     * packages.list (early boot / PMS rescan): the scan itself still
     * refuses to crown a same-key sibling while the preferred package
     * is installed, and crowns it as soon as it appears. Gating the
     * rescan on the preferred package already being listed left the
     * sibling crowned across reboots on device (#72).
     */
    bool throne_stolen = manager_exist && crowned_pkg &&
                         strncmp(crowned_pkg, KSU_MANAGER_PACKAGE, KSU_MAX_PACKAGE_NAME) != 0;
    if (throne_stolen)
        pr_info("Throne held by %s, preferred is %s (installed=%d), rescanning\n", crowned_pkg,
                KSU_MANAGER_PACKAGE, uid_list_has_package(&uid_list, KSU_MANAGER_PACKAGE));

    if (!manager_exist) {
        if (ksu_is_manager_appid_valid()) {
            pr_info("manager is uninstalled, invalidate it!\n");
            ksu_invalidate_manager_uid();
            /*
             * Search in the SAME round instead of bailing to prune:
             * the reinstall's packages.list event may be the last
             * one for a long time, and the old code needed a second
             * event before the new uid could be crowned.
             */
        }
        /*
         * Drop the path cache: an overlay reinstall can keep the same
         * /data/app path, and a path cached as non-matching under an
         * older build would skip the manager forever.
         */
        clear_apk_path_cache();
        pr_info("Searching manager...\n");
        search_manager("/data/app", 2, &uid_list);
        pr_info("Search manager finished\n");
    } else if (throne_stolen || ksu_force_manager_scan) {
        clear_apk_path_cache();
        pr_info("Forcing manager search...\n");
        search_manager("/data/app", 2, &uid_list);
        pr_info("Search manager finished\n");
    }
    ksu_force_manager_scan = false;

    /*
     * StarSU #73: boot_completed scan can run before packages.list /
     * /data/app are fully ready, and no later event may arrive.
     * If the preferred manager is installed but still not crowned,
     * retry a few times instead of staying rootless until reinstall.
     */
    {
        const char *now_pkg = uid_list_package_of_appid(&uid_list, ksu_get_manager_appid());
        bool preferred_crowned = now_pkg && strncmp(now_pkg, KSU_MANAGER_PACKAGE, KSU_MAX_PACKAGE_NAME) == 0;
        if (!preferred_crowned &&
            (uid_list_has_package(&uid_list, KSU_MANAGER_PACKAGE) || !ksu_is_manager_appid_valid()) &&
            throne_retry_count < 12) {
            throne_retry_count++;
            pr_info("Preferred manager not crowned yet, retry %d in 10s\n", throne_retry_count);
            schedule_delayed_work(&throne_retry_work, msecs_to_jiffies(10000));
        } else if (preferred_crowned) {
            throne_retry_count = 0;
        }
    }

prune:
    // then prune the allowlist
    ksu_prune_allowlist(is_uid_exist, &uid_list);
out:
    // free uid_list
    list_for_each_entry_safe (np, n, &uid_list, list) {
        list_del(&np->list);
        kfree(np);
    }
out_revert_cred:
    revert_creds(old_cred);
}

void track_throne(bool prune_only)
{
    mutex_lock(&throne_lock);
    do_track_throne(prune_only);
    mutex_unlock(&throne_lock);
}

static void throne_retry_workfn(struct work_struct *work)
{
    track_throne(false);
}

void track_throne_force(void)
{
    /*
     * Set the force flag and consume it under the same hold so a concurrent
     * observer scan cannot clear a request that just arrived.
     */
    mutex_lock(&throne_lock);
    /*
     * Drop the path cache before the scan. search_manager() skips every APK
     * whose path is already cached, so a signature registered after the first
     * scan would keep hitting "cached" and stay unevaluated: register-then-
     * rescan could only take effect after a reboot or a reinstall. The clear
     * belongs here rather than in do_track_throne()'s force branch because the
     * forced request also lands in the "no manager crowed yet" branch, which
     * runs the same cached search. A bail-out further down (unparsable
     * packages.list) leaves the cache empty, which only costs the next scan one
     * extra pass.
     */
    clear_apk_path_cache();
    ksu_force_manager_scan = true;
    do_track_throne(false);
    mutex_unlock(&throne_lock);
}

void __init ksu_throne_tracker_init()
{
    // nothing to do
}

void __exit ksu_throne_tracker_exit()
{
    struct apk_path_hash *pos, *n;

    mutex_lock(&throne_lock);
    list_for_each_entry_safe (pos, n, &apk_path_hash_list, list) {
        list_del(&pos->list);
        kfree(pos);
    }
    mutex_unlock(&throne_lock);
}
