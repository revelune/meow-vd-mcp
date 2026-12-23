/*
 * vd_launcher.c — Clean-room Apache-2.0 UID 0 -> UID 2000 (com.android.shell) launcher.
 *
 * Android's system services require app_process daemons using com.android.shell
 * to run under UID 2000 with standard ADB shell supplementary groups (including
 * AID_INET=3003 for loopback TCP IPC). Running directly as UID 0 causes
 * SecurityException ("packageName must match the calling uid").
 *
 * Build (Android NDK):
 *   aarch64-linux-android24-clang -O2 -Wall -Wextra -o vd-launcher-arm64 vd_launcher.c
 */

#include <errno.h>
#include <grp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define AID_SHELL 2000

/* Standard Android shell supplementary GIDs (includes AID_INET=3003, AID_GRAPHICS=1003, AID_INPUT=1004, AID_LOG=1007, AID_READPROC=3009). */
static const gid_t SHELL_SUPP_GROUPS[] = {
    1003, /* AID_GRAPHICS */
    1004, /* AID_INPUT */
    1007, /* AID_LOG */
    1011, /* AID_ADB */
    1015, /* AID_SDCARD_RW */
    1028, /* AID_SDCARD_R */
    3001, /* AID_NET_BT_ADMIN */
    3002, /* AID_NET_BT */
    3003, /* AID_INET */
    3006, /* AID_NET_BW_STATS */
    3009, /* AID_READPROC */
    3011  /* AID_UHID */
};

int main(int argc, char *argv[]) {
    if (argc < 2) {
        fprintf(stderr, "Usage: %s <program> [args...]\n", argv[0]);
        return 2;
    }

    if (geteuid() == 0) {
        size_t ngroups = sizeof(SHELL_SUPP_GROUPS) / sizeof(SHELL_SUPP_GROUPS[0]);
        if (setgroups(ngroups, SHELL_SUPP_GROUPS) != 0) {
            fprintf(stderr, "[vd-launcher] setgroups failed: %s\n", strerror(errno));
            return 1;
        }
        if (setgid(AID_SHELL) != 0) {
            fprintf(stderr, "[vd-launcher] setgid(2000) failed: %s\n", strerror(errno));
            return 1;
        }
        if (setuid(AID_SHELL) != 0) {
            fprintf(stderr, "[vd-launcher] setuid(2000) failed: %s\n", strerror(errno));
            return 1;
        }
    }

    execvp(argv[1], &argv[1]);
    fprintf(stderr, "[vd-launcher] execvp(%s) failed: %s\n", argv[1], strerror(errno));
    return 127;
}
