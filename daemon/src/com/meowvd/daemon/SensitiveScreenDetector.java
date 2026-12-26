package com.meowvd.daemon;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java detector for sensitive Android screens (banking, payment/wallet,
 * password managers, keyguard/lockscreen/credential confirmation, and password input nodes).
 * Uses zero Android SDK or hidden-API dependencies so it compiles cleanly under javac --release 11/17.
 */
public final class SensitiveScreenDetector {

    /** Structured outcome of a sensitive-screen evaluation. */
    public static final class Result {
        public final boolean sensitive;
        public final String reason;
        public final String matchedPackage;
        public final String matchedActivity;
        public final boolean hasPasswordField;

        public Result(
            boolean sensitive,
            String reason,
            String matchedPackage,
            String matchedActivity,
            boolean hasPasswordField
        ) {
            this.sensitive = sensitive;
            this.reason = reason != null ? reason : "";
            this.matchedPackage = matchedPackage != null ? matchedPackage : "";
            this.matchedActivity = matchedActivity != null ? matchedActivity : "";
            this.hasPasswordField = hasPasswordField;
        }

        public boolean isSensitive() {
            return sensitive;
        }

        public String getReason() {
            return reason;
        }

        public String getMatchedPackage() {
            return matchedPackage;
        }

        public String getMatchedActivity() {
            return matchedActivity;
        }

        public boolean hasPasswordField() {
            return hasPasswordField;
        }

        @Override
        public String toString() {
            return "Result{sensitive=" + sensitive
                + ", reason='" + reason + '\''
                + ", matchedPackage='" + matchedPackage + '\''
                + ", matchedActivity='" + matchedActivity + '\''
                + ", hasPasswordField=" + hasPasswordField + '}';
        }
    }

    private static final Set<String> SENSITIVE_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        // Banking (China & Global)
        "com.icbc",
        "com.ccb",
        "com.chinamworld.main",
        "com.chinamworld.bocmbci",
        "com.android.bankabc",
        "com.bankcomm",
        "cmb.pb",
        "com.cgbchina",
        "com.spdb",
        "com.ecitic.bank",
        "com.cebbank",
        "com.cib.cibmb",
        "com.hxb",
        "com.cmbc",
        "com.yitong.mbank",
        "com.psbc",
        "com.mybank",
        "com.webank",
        "com.pingan.paces",
        "com.unionpay",
        "com.chase.sig.android",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "com.americanexpress.android.acctsvcs.us",
        "com.konylabs.capitalone",
        "com.hsbc.hsbcukmobilebanking",
        "uk.co.hsbc",
        "com.barclays.android",
        "com.revolut.revolut",
        "com.nu.production",
        "co.uk.getmondo",
        "com.starlingbank.android",
        // Payments & Wallets (WeChat Pay is matched via activity keywords so chat stays usable)
        "com.eg.android.alipaygphone",
        "com.eg.android.alipaygphonerc",
        "hk.alipay.wallet",
        "com.alipay",
        "com.tenpay",
        "com.tencent.wallet",
        "com.google.android.apps.walletnfcrel",
        "com.google.android.apps.nbu.paisa.user",
        "com.google.android.gms.wallet",
        "com.google.android.gms.pay",
        "com.samsung.android.spay",
        "com.huawei.wallet",
        "com.mipay.wallet",
        "com.xiaomi.payment",
        "com.finshell.wallet",
        "com.oppo.pay",
        "com.vivo.wallet",
        "com.jd.jrapp",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.coinbase.android",
        "com.binance.dev",
        "com.okinc.okex.gp",
        // Password managers & 2FA authenticators
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "keepass2android.keepass2android",
        "keepass2android.keepass2android_nonet",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.kunzisoft.keepass.pro",
        "com.android.keepass",
        "com.dashlane",
        "com.lastpass.lpandroid",
        "proton.android.pass",
        "io.enpass.app",
        "com.nordpass.android.app.password.manager",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.authy.authy",
        "org.fedorahosted.freeotp",
        "com.beemdevelopment.aegis",
        "me.jmh.authenticatorpro",
        // Android Keyguard, Lockscreen, Biometrics & Credential confirmation
        "com.android.keyguard",
        "com.google.android.keyguard",
        "com.android.biometrics",
        "com.google.android.biometrics",
        "com.android.settings.password",
        "com.android.credentialmanager",
        "com.google.android.gms.auth"
    )));

    private static final String[] SENSITIVE_PREFIXES = new String[]{
        "com.alipay.",
        "com.tenpay.",
        "com.icbc.",
        "com.ccb.",
        "com.chinamworld.",
        "com.bankcomm.",
        "com.cgbchina.",
        "com.cebbank.",
        "com.ecitic.bank.",
        "com.chase.",
        "com.citi.",
        "com.hsbc.",
        "com.barclays.",
        "com.revolut.",
        "com.paypal.",
        "com.coinbase.",
        "com.binance.",
        "com.okinc.",
        "keepass2android.",
        "com.kunzisoft.keepass.",
        "com.google.android.gms.wallet.",
        "com.google.android.gms.auth."
    };

    private static final String[] STRONG_ACTIVITY_SUBSTRINGS = new String[]{
        "cashier",
        "password",
        "passwd",
        "passcode",
        "keyguard",
        "biometric",
        "credential",
        "lockscreen",
        "applock",
        "unlock",
        "wallet",
        "bank",
        "verify",
        "alipay",
        "wechatpay",
        "tenpay",
        "payment",
        "pincode",
        "bouncer",
        "remittance"
    };

    private static final Set<String> EXACT_ACTIVITY_TOKENS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "pay",
        "payment",
        "payments",
        "cashier",
        "password",
        "passwd",
        "passcode",
        "lock",
        "unlock",
        "lockscreen",
        "applock",
        "pin",
        "pincode",
        "biometric",
        "biometrics",
        "keyguard",
        "wallet",
        "bank",
        "banking",
        "auth",
        "oauth",
        "authenticate",
        "authentication",
        "authenticator",
        "authorize",
        "authorization",
        "verify",
        "verification",
        "credential",
        "credentials",
        "otp",
        "totp",
        "hotp",
        "mfa",
        "bouncer",
        "checkout",
        "remit",
        "remittance"
    )));

    private static final String[] SAFE_PIN_PREFIXES = new String[]{
        "pincode",
        "pinentry",
        "pininput",
        "pinpad",
        "pinlock",
        "pinscreen",
        "pinverify",
        "pindialog",
        "pinactivity",
        "pinauth",
        "pincheck"
    };

    private SensitiveScreenDetector() {}

    /**
     * Deterministically checks whether the given top package, top activity, and password-node
     * flag represent a sensitive screen.
     */
    public static Result check(String topPackage, String topActivity, boolean hasPasswordField) {
        String pkg = topPackage != null ? topPackage.trim() : "";
        String act = topActivity != null ? topActivity.trim() : "";
        String pkgLower = pkg.toLowerCase(Locale.ROOT);

        String matchedPkg = "";
        String matchedAct = "";
        List<String> reasons = new ArrayList<>(3);

        if (!pkgLower.isEmpty() && isSensitivePackage(pkgLower)) {
            matchedPkg = pkg;
            reasons.add("sensitive_package");
        }

        if (!act.isEmpty()) {
            String keyword = findSensitiveActivityKeyword(act);
            if (keyword != null) {
                matchedAct = act;
                reasons.add("sensitive_activity:" + keyword);
            }
        }

        if (hasPasswordField) {
            reasons.add("password_field");
        }

        if (reasons.isEmpty()) {
            return new Result(false, "", "", "", false);
        }

        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < reasons.size(); i++) {
            if (i > 0) joined.append(", ");
            joined.append(reasons.get(i));
        }
        return new Result(true, joined.toString(), matchedPkg, matchedAct, hasPasswordField);
    }

    public static boolean isSensitivePackage(String packageName) {
        if (packageName == null) return false;
        String pkg = packageName.trim().toLowerCase(Locale.ROOT);
        if (pkg.isEmpty()) return false;
        if (SENSITIVE_PACKAGES.contains(pkg)) return true;
        for (String entry : SENSITIVE_PACKAGES) {
            if (pkg.startsWith(entry + ".")) return true;
        }
        for (String prefix : SENSITIVE_PREFIXES) {
            if (pkg.startsWith(prefix)) return true;
        }
        return false;
    }

    public static String findSensitiveActivityKeyword(String activityName) {
        if (activityName == null) return null;
        String act = activityName.trim();
        if (act.isEmpty()) return null;

        String lower = act.toLowerCase(Locale.ROOT);
        for (String kw : STRONG_ACTIVITY_SUBSTRINGS) {
            if (lower.contains(kw)) {
                return kw;
            }
        }

        List<String> tokens = tokenizeComponent(act);
        for (String token : tokens) {
            if (EXACT_ACTIVITY_TOKENS.contains(token)) {
                return token;
            }
            if (token.startsWith("pay") && !token.equals("payload")) {
                return "pay";
            }
            if (token.startsWith("lock")) {
                return "lock";
            }
            if (token.startsWith("auth") && !token.startsWith("author")) {
                return "auth";
            }
            if (token.startsWith("otp")) {
                return "otp";
            }
            for (String pinPrefix : SAFE_PIN_PREFIXES) {
                if (token.startsWith(pinPrefix)) {
                    return "pin";
                }
            }
        }
        return null;
    }

    private static List<String> tokenizeComponent(String text) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (!Character.isLetterOrDigit(c)) {
                flushToken(tokens, current);
                continue;
            }
            if (current.length() > 0 && Character.isUpperCase(c)) {
                char prev = text.charAt(i - 1);
                char next = (i + 1 < len) ? text.charAt(i + 1) : '\0';
                boolean boundaryAfterLowerOrDigit = Character.isLowerCase(prev) || Character.isDigit(prev);
                boolean acronymEnd = Character.isUpperCase(prev) && next != '\0' && Character.isLowerCase(next);
                if (boundaryAfterLowerOrDigit || acronymEnd) {
                    flushToken(tokens, current);
                }
            }
            current.append(Character.toLowerCase(c));
        }
        flushToken(tokens, current);
        return tokens;
    }

    private static void flushToken(List<String> tokens, StringBuilder current) {
        if (current.length() > 0) {
            tokens.add(current.toString());
            current.setLength(0);
        }
    }
}
