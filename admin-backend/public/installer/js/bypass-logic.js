// Pure logic helpers for Android account bypass, secondary users, DPM errors,
// unlock detection, and accessibility merging (zero DOM/WebUSB dependencies).

export const VALID_PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$/;
export const VALID_DEX_PATH_RE = /^\/data\/local\/tmp\/[a-zA-Z0-9._-]+$/;
export const VALID_ADMIN_CLASS_RE = /^\.?[a-zA-Z0-9_.]+$/;
export const CVE_2025_48633_PATCH_DATE = '2025-12-01';

const KEYBOARD_SAFETY_RE = /inputmethod|honeyboard|gboard|swiftkey|ime\b/i;
const UNBYPASSABLE_TYPE_RE = /work|knox|enterprise|mdm|xiaomi|miui/i;
const XIAOMI_BRAND_RE = /xiaomi|redmi|poco/i;
const LOCKSCREEN_LOCKED_RE = /isStatusBarKeyguard=true|mDreamingLockscreen=true|mShowingLockscreen=true|mKeyguardShowing=true|mShowing=true/i;

export function escapeHtml(v) {
    return String(v == null ? '' : v)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;')
        .replace(/'/g, '&#39;');
}

export function parseUsersOutput(rawOutput) {
    const allUsers = [];
    if (!rawOutput || typeof rawOutput !== 'string') {
        return { allUsers, secondaryUsers: [] };
    }

    const lines = rawOutput.split(/\r?\n/);
    const userRe = /UserInfo\{(\d+):([^:]*):([^}]*)\}/g;

    for (const line of lines) {
        const lowerLine = line.toLowerCase();
        const isPreCreated = lowerLine.includes('pre-created') || lowerLine.includes('for_testing');
        let match;
        userRe.lastIndex = 0;
        while ((match = userRe.exec(line)) !== null) {
            const id = parseInt(match[1], 10);
            const name = (match[2] || '').trim();
            const flags = (match[3] || '').trim();
            if (isNaN(id)) continue;

            allUsers.push({
                id,
                name,
                flags,
                isPrimary: id === 0,
                isPreCreated,
                isDualMessenger: id === 95 || /dual/i.test(name),
                isSecureFolder: id === 150 || /knox|secure\s*folder/i.test(name),
                isWorkProfile: /work|managed/i.test(name),
                isPrivateSpace: /private/i.test(name)
            });
        }
    }

    return {
        allUsers,
        secondaryUsers: allUsers.filter(u => !u.isPrimary && !u.isPreCreated)
    };
}

export function parseQueryServicesPackages(rawOutput) {
    const unique = new Set();
    if (!rawOutput || typeof rawOutput !== 'string') {
        return [];
    }

    const re = /packageName=([a-zA-Z0-9_.]+)/g;
    let match;
    while ((match = re.exec(rawOutput)) !== null) {
        const pkg = (match[1] || '').trim();
        if (VALID_PKG_RE.test(pkg)) {
            unique.add(pkg);
        }
    }
    return Array.from(unique);
}

export function parsePackageListOutput(rawOutput) {
    const set = new Set();
    if (!rawOutput || typeof rawOutput !== 'string') {
        return set;
    }
    const lines = rawOutput.split(/\r?\n/);
    for (const line of lines) {
        const trimmed = line.trim();
        if (trimmed.startsWith('package:')) {
            const pkg = trimmed.substring(8).trim();
            if (VALID_PKG_RE.test(pkg)) {
                set.add(pkg);
            }
        }
    }
    return set;
}

export function isProtectedPackage(pkg, protectedPackages = []) {
    if (!pkg || typeof pkg !== 'string' || !VALID_PKG_RE.test(pkg)) {
        return true;
    }
    if (KEYBOARD_SAFETY_RE.test(pkg)) {
        return true;
    }
    for (const p of protectedPackages) {
        if (pkg === p || pkg.startsWith(p + '.')) {
            return true;
        }
    }
    return false;
}

export function resolvePackageForAccountType(accountType, authMap, installedPackages, accountPkgMap = {}) {
    if (!accountType || typeof accountType !== 'string') return null;

    const hasInstalled = installedPackages && installedPackages.size > 0;

    // 1. Dynamic authenticator map from dumpsys
    if (authMap && typeof authMap.has === 'function' && authMap.has(accountType)) {
        const pkg = authMap.get(accountType);
        if (!hasInstalled || installedPackages.has(pkg)) {
            return pkg;
        }
    }

    // 2. Curated static fallback map
    if (accountPkgMap && accountPkgMap[accountType]) {
        const pkg = accountPkgMap[accountType];
        if (!hasInstalled || installedPackages.has(pkg)) {
            return pkg;
        }
    }

    // 3. Direct match: accountType is itself an installed package
    if (installedPackages && installedPackages.has(accountType)) {
        return accountType;
    }

    // 4. Stem prefix match (e.g. com.app.account -> com.app)
    if (installedPackages) {
        for (const pkg of installedPackages) {
            if (accountType === pkg || accountType.startsWith(pkg + '.')) {
                return pkg;
            }
        }
    }

    // 5. Strip common suffixes and test
    const stripped = accountType.replace(/\.(account|sync|login|auth|provider|exchange|pop3|legacyimap)$/i, '');
    if (installedPackages && installedPackages.has(stripped)) {
        return stripped;
    }

    // 6. Substring prefix match across installed packages
    if (installedPackages) {
        for (const pkg of installedPackages) {
            if (pkg.startsWith(stripped)) {
                return pkg;
            }
        }
    }

    // Fallback: if accountType looks like a package name
    if (accountType.includes('.') && VALID_PKG_RE.test(accountType)) {
        if (!hasInstalled || installedPackages.has(accountType)) {
            return accountType;
        }
    }

    return null;
}

export function buildBypassPlan({
    activeAccounts = [],
    authMap = new Map(),
    queryServicePackages = [],
    enabledPackages = new Set(),
    installedPackages = new Set(),
    protectedPackages = [],
    accountPkgMap = {},
    knownOffenders = [],
    manufacturer = ''
} = {}) {
    const candidates = new Set();
    const activeAccountPackages = new Set();
    const unbypassableAccounts = [];
    const unresolvedAccounts = [];

    let hasGoogleAccount = false;
    let hasSamsungAccount = false;
    let hasXiaomiAccount = false;

    for (const acc of activeAccounts) {
        const type = (acc && acc.type) || '';
        const lowerType = type.toLowerCase();

        if (lowerType.includes('google')) hasGoogleAccount = true;
        if (lowerType.includes('samsung') || lowerType.includes('osp')) hasSamsungAccount = true;
        if (lowerType.includes('xiaomi') || lowerType.includes('miui')) hasXiaomiAccount = true;

        if (UNBYPASSABLE_TYPE_RE.test(type)) {
            unbypassableAccounts.push(acc);
            continue;
        }

        const pkg = resolvePackageForAccountType(type, authMap, installedPackages, accountPkgMap);
        if (pkg && VALID_PKG_RE.test(pkg)) {
            if (isProtectedPackage(pkg, protectedPackages)) {
                unbypassableAccounts.push(acc);
            } else {
                activeAccountPackages.add(pkg);
                candidates.add(pkg);
            }
        } else {
            unresolvedAccounts.push(acc);
        }
    }

    if (hasGoogleAccount) {
        [
            'com.google.android.gms',
            'com.google.android.gsf',
            'com.google.android.gm',
            'com.android.vending',
            'com.google.android.apps.tachyon'
        ].forEach(p => candidates.add(p));
    }

    if (hasSamsungAccount) {
        [
            'com.samsung.android.mobileservice',
            'com.osp.app.signin',
            'com.samsung.android.scloud',
            'com.samsung.android.authfw',
            'com.samsung.android.coreapps'
        ].forEach(p => candidates.add(p));
    }

    if (Array.isArray(queryServicePackages) && queryServicePackages.length > 0) {
        for (const pkg of queryServicePackages) {
            if (VALID_PKG_RE.test(pkg)) {
                candidates.add(pkg);
            }
        }
    } else if (Array.isArray(knownOffenders)) {
        for (const off of knownOffenders) {
            if (VALID_PKG_RE.test(off)) {
                candidates.add(off);
            }
        }
    }

    const hasEnabledFilter = enabledPackages && enabledPackages.size > 0;
    const hasInstalledFilter = installedPackages && installedPackages.size > 0;

    const filterEligible = (pkg) => {
        if (!VALID_PKG_RE.test(pkg)) return false;
        if (isProtectedPackage(pkg, protectedPackages)) return false;
        if (hasEnabledFilter) return enabledPackages.has(pkg);
        if (hasInstalledFilter) return installedPackages.has(pkg);
        return true;
    };

    const packagesToDisable = Array.from(candidates).filter(filterEligible);
    const eligibleActiveAccountPackages = Array.from(activeAccountPackages).filter(filterEligible);

    return {
        packagesToDisable,
        activeAccountPackages: eligibleActiveAccountPackages,
        unbypassableAccounts,
        unresolvedAccounts,
        hasGoogleAccount,
        hasSamsungAccount,
        hasXiaomiAccount,
        isXiaomiDevice: XIAOMI_BRAND_RE.test(manufacturer || '')
    };
}

export function classifyDpmError(rawOutput) {
    const low = String(rawOutput || '').toLowerCase();
    if (!low.trim()) return 'unknown';

    if (
        low.includes('already a device owner') ||
        low.includes('device owner is already set') ||
        low.includes('is already the device owner')
    ) {
        return 'owner_already_set';
    }
    if (
        low.includes('success') ||
        low.includes('set to package') ||
        low.includes('device owner set')
    ) {
        return 'success';
    }
    if (
        low.includes('already some accounts') ||
        low.includes('trying to set the device owner') ||
        low.includes('accounts on the device')
    ) {
        return 'accounts_present';
    }
    if (
        low.includes('already several users') ||
        low.includes('non-system user') ||
        low.includes('several users on the device')
    ) {
        return 'multiple_users';
    }
    if (
        low.includes('unknown admin') ||
        low.includes('not active admin') ||
        low.includes('invalid component') ||
        low.includes('illegalargumentexception')
    ) {
        return 'unknown_admin';
    }
    if (
        low.includes('securityexception') ||
        low.includes('not allowed') ||
        low.includes('permission denied')
    ) {
        return 'security_restriction';
    }
    if (
        (low.includes("can't set package") && low.includes('as device owner')) ||
        (low.includes('cannot set') && low.includes('as device owner'))
    ) {
        return 'cant_set_owner';
    }
    return 'unknown';
}

export function isDeviceUnlockedFromDumps(windowDump, userDump = '') {
    const win = String(windowDump || '');
    const usr = String(userDump || '');

    if (!win.trim() && !usr.trim()) {
        return false;
    }

    if (win && LOCKSCREEN_LOCKED_RE.test(win)) {
        return false;
    }

    if (usr) {
        const user0Line = usr.split(/\r?\n/).find(line => line.includes('UserInfo{0:'));
        if (user0Line && user0Line.includes('RUNNING_LOCKED') && !user0Line.includes('RUNNING_UNLOCKED')) {
            return false;
        }
    }

    return true;
}

export function isCve202548633Patched(sdkVersion = 0, securityPatch = '') {
    const sdk = Number(sdkVersion) || 0;
    if (sdk >= 36) {
        return true;
    }
    if (sdk >= 33) {
        const match = String(securityPatch || '').trim().match(/^(\d{4}-\d{2}-\d{2})/);
        if (match && match[1] >= CVE_2025_48633_PATCH_DATE) {
            return true;
        }
    }
    return false;
}

export const DEFAULT_SETUP_COMPAT_CONFIG = Object.freeze({
    version: 1,
    setupStateEnabled: true,
    minSdk: 31,
    blockedRules: []
});

export function canUseSetupStateBypass(sdkVersion = 0) {
    return (Number(sdkVersion) || 0) >= 31;
}

export function evaluateSetupStateCompatibility({
    sdkVersion = 0,
    securityPatch = '',
    manufacturer = '',
    compatConfig = null
} = {}) {
    const sdk = Number(sdkVersion) || 0;
    const patchMatch = String(securityPatch || '').trim().match(/^(\d{4}-\d{2}-\d{2})/);
    const patch = patchMatch ? patchMatch[1] : '';
    const mfr = String(manufacturer || '').trim().toLowerCase();

    const cfg = (compatConfig && typeof compatConfig === 'object' && !Array.isArray(compatConfig))
        ? compatConfig
        : DEFAULT_SETUP_COMPAT_CONFIG;

    const minSdk = Number.isInteger(cfg.minSdk) && cfg.minSdk >= 31 ? cfg.minSdk : 31;
    if (sdk < minSdk) {
        return { allowed: false, reason: 'sdk_too_low', ruleId: '' };
    }
    if (cfg.setupStateEnabled === false) {
        return { allowed: false, reason: 'disabled_by_kill_switch', ruleId: 'global' };
    }

    const rules = Array.isArray(cfg.blockedRules) ? cfg.blockedRules : [];
    for (const rule of rules) {
        if (!rule || typeof rule !== 'object' || Array.isArray(rule)) continue;

        const hasMfr = rule.manufacturer !== undefined && rule.manufacturer !== null && rule.manufacturer !== '';
        const hasMinSdk = Number.isInteger(rule.minSdk);
        const hasMaxSdk = Number.isInteger(rule.maxSdk);
        const hasMinPatch = typeof rule.minSecurityPatch === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(rule.minSecurityPatch.trim());
        const hasMaxPatch = typeof rule.maxSecurityPatch === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(rule.maxSecurityPatch.trim());
        if (!hasMfr && !hasMinSdk && !hasMaxSdk && !hasMinPatch && !hasMaxPatch) continue;

        if (hasMfr) {
            const list = Array.isArray(rule.manufacturer) ? rule.manufacturer : [rule.manufacturer];
            const mfrMatched = list.some(item => {
                const token = String(item || '').trim().toLowerCase();
                if (!token) return false;
                if (token === '*') return true;
                return mfr.includes(token);
            });
            if (!mfrMatched) continue;
        }
        if (hasMinSdk && sdk < rule.minSdk) continue;
        if (hasMaxSdk && sdk > rule.maxSdk) continue;
        if (hasMinPatch && (!patch || patch < rule.minSecurityPatch.trim())) continue;
        if (hasMaxPatch && (!patch || patch > rule.maxSecurityPatch.trim())) continue;

        return {
            allowed: false,
            reason: String(rule.reason || 'blocked_by_compat_rule'),
            ruleId: String(rule.id || '')
        };
    }

    return { allowed: true, reason: 'allowed', ruleId: '' };
}

export function shouldAttemptLevel3Reboot({
    sdkVersion = 0,
    securityPatch = '',
    allowAutoReboot = false,
    dpmErrorCode = '',
    disabledPackages = [],
    skippedPackages = [],
    activeAccountPackages = []
} = {}) {
    if (dpmErrorCode !== 'accounts_present') {
        return { shouldReboot: false, reason: 'not_accounts_error', blockingSkipped: [] };
    }
    if (!allowAutoReboot) {
        return { shouldReboot: false, reason: 'reboot_disabled_by_user', blockingSkipped: [] };
    }
    if ((sdkVersion || 0) < 34) {
        return { shouldReboot: false, reason: 'pre_android_14', blockingSkipped: [] };
    }
    if ((sdkVersion || 0) >= 36) {
        return { shouldReboot: false, reason: 'android_16_patched_cve_2025_48633', blockingSkipped: [] };
    }
    if (isCve202548633Patched(sdkVersion, securityPatch)) {
        return { shouldReboot: false, reason: 'security_patch_cve_2025_48633', blockingSkipped: [] };
    }
    if (!Array.isArray(disabledPackages) || disabledPackages.length === 0) {
        return { shouldReboot: false, reason: 'nothing_disabled', blockingSkipped: [] };
    }

    const skippedSet = new Set(Array.isArray(skippedPackages) ? skippedPackages : []);
    const blockingSkipped = (Array.isArray(activeAccountPackages) ? activeAccountPackages : [])
        .filter(pkg => skippedSet.has(pkg));

    if (blockingSkipped.length > 0) {
        return {
            shouldReboot: false,
            reason: 'active_authenticator_blocked_by_oem',
            blockingSkipped
        };
    }

    return { shouldReboot: true, reason: 'android_14_plus_account_cache', blockingSkipped: [] };
}

export function buildAtomicSetupBypassCommand({
    dexPath = '/data/local/tmp/.locksuite_setup_helper.dex',
    targetPackage = '',
    deviceAdmin = '',
    userId = 0
} = {}) {
    const cleanDex = String(dexPath || '').trim();
    const cleanPkg = String(targetPackage || '').trim();
    const cleanAdmin = String(deviceAdmin || '').trim();
    const uid = Number.isInteger(userId) && userId >= 0 ? userId : -1;

    if (!VALID_DEX_PATH_RE.test(cleanDex)) {
        throw new Error(`Invalid dexPath: ${cleanDex}`);
    }
    if (!VALID_PKG_RE.test(cleanPkg)) {
        throw new Error(`Invalid targetPackage: ${cleanPkg}`);
    }
    if (!VALID_ADMIN_CLASS_RE.test(cleanAdmin)) {
        throw new Error(`Invalid deviceAdmin: ${cleanAdmin}`);
    }
    if (uid < 0) {
        throw new Error(`Invalid userId: ${userId}`);
    }

    const shortAdmin = cleanAdmin.startsWith('.') ? cleanAdmin : `.${cleanAdmin}`;
    const fullAdmin = cleanAdmin.startsWith('.') ? `${cleanPkg}${cleanAdmin}` : cleanAdmin;
    const compShort = `${cleanPkg}/${shortAdmin}`;
    const compFull = `${cleanPkg}/${fullAdmin}`;

    // Single atomic POSIX sh block: zero USB round-trips while user_setup_complete == 0.
    // `settings --user <uid>` MUST precede the verb (get/put) per SettingsService.java.
    // IMPORTANT: Never emit `;` immediately after `then` or `else` (fatal syntax error in POSIX sh / mksh).
    const dpmBlock = [
        'if [ "$F1_RC" -eq 0 ] && [ "$F1_OK" -eq 1 ]; then',
        ' printf \'LS_STAGE=DPM_ATTEMPTED\\n\';',
        ' DPM_BIN="dpm";',
        ' DPM_OUT=$(dpm set-device-owner --user "$UID_VAL" "$COMP_SHORT" 2>&1); DPM_RC=$?;',
        ' case "$DPM_OUT" in *"not found"*|*"No such file"*|*"inaccessible"*) DPM_BIN="cmd device_policy"; DPM_OUT=$(cmd device_policy set-device-owner --user "$UID_VAL" "$COMP_SHORT" 2>&1); DPM_RC=$? ;; esac;',
        ' case "$DPM_OUT" in *"Unknown admin"*|*"unknown admin"*|*"Invalid component"*|*"invalid component"*) DPM_OUT=$($DPM_BIN set-device-owner --user "$UID_VAL" "$COMP_FULL" 2>&1); DPM_RC=$? ;; esac;',
        'else',
        ' printf \'LS_STAGE=HELPER_FAIL\\n\';',
        'fi'
    ].join('');

    return [
        "trap '' HUP",
        `DEX='${cleanDex}'`,
        `chmod 0444 "$DEX" 2>/dev/null || true`,
        `UID_VAL='${uid}'`,
        `COMP_SHORT='${compShort}'`,
        `COMP_FULL='${compFull}'`,
        `ORIG=$(settings --user "$UID_VAL" get secure user_setup_complete 2>/dev/null | tr -d '\\r\\n')`,
        `[ "$ORIG" = "0" ] || ORIG="1"`,
        `printf 'LS_ORIG=%s\\n' "$ORIG"`,
        // Non-mutating Dry-Run Step 1: verify `settings put secure` permission without changing state.
        `DRY_PUT=$(settings --user "$UID_VAL" put secure user_setup_complete "$ORIG" 2>&1); DRY_PUT_RC=$?`,
        `DRY_PUT_FLAT=$(printf '%s' "$DRY_PUT" | tr '\\r\\n' '  ')`,
        `printf 'LS_DRY_PUT_RC=%s\\nLS_DRY_PUT=%s\\n' "$DRY_PUT_RC" "$DRY_PUT_FLAT"`,
        `case "$DRY_PUT" in *[Ee]xception*|*[Ee]rror*|*[Dd]enied*|*SECURITY*) DRY_PUT_BAD=1 ;; *) DRY_PUT_BAD=0 ;; esac`,
        `if [ "$DRY_PUT_RC" -ne 0 ] || [ "$DRY_PUT_BAD" -eq 1 ]; then printf 'LS_STAGE=DRY_PUT_FAIL\\n'; rm -f "$DEX" 2>/dev/null || true; exit 0; fi`,
        // Non-mutating Dry-Run Step 2: verify SetupHelper DEX + Binder call while state is still ORIG.
        `DRY_H=$(CLASSPATH="$DEX" app_process /system/bin com.locksuite.SetupHelper "$UID_VAL" 2>&1); DRY_H_RC=$?`,
        `DRY_H_FLAT=$(printf '%s' "$DRY_H" | tr '\\r\\n' '  ')`,
        `case "$DRY_H" in *"LOCKSUITE_SETUP_OK:$UID_VAL"*) DRY_H_OK=1 ;; *) DRY_H_OK=0 ;; esac`,
        `printf 'LS_DRY_H_RC=%s\\nLS_DRY_H_OK=%s\\nLS_DRY_H=%s\\n' "$DRY_H_RC" "$DRY_H_OK" "$DRY_H_FLAT"`,
        `if [ "$DRY_H_RC" -ne 0 ] || [ "$DRY_H_OK" -ne 1 ]; then printf 'LS_STAGE=DRY_HELPER_FAIL\\n'; rm -f "$DEX" 2>/dev/null || true; exit 0; fi`,
        `PUT0=$(settings --user "$UID_VAL" put secure user_setup_complete 0 2>&1); PUT0_RC=$?`,
        `PUT0_FLAT=$(printf '%s' "$PUT0" | tr '\\r\\n' '  ')`,
        `printf 'LS_PUT0_RC=%s\\nLS_PUT0=%s\\n' "$PUT0_RC" "$PUT0_FLAT"`,
        `case "$PUT0" in *[Ee]xception*|*[Ee]rror*|*[Dd]enied*|*SECURITY*) PUT0_BAD=1 ;; *) PUT0_BAD=0 ;; esac`,
        `if [ "$PUT0_RC" -ne 0 ] || [ "$PUT0_BAD" -eq 1 ]; then printf 'LS_STAGE=PUT0_FAIL\\n'; rm -f "$DEX" 2>/dev/null || true; exit 0; fi`,
        `F1=$(CLASSPATH="$DEX" app_process /system/bin com.locksuite.SetupHelper "$UID_VAL" 2>&1); F1_RC=$?`,
        `F1_FLAT=$(printf '%s' "$F1" | tr '\\r\\n' '  ')`,
        `case "$F1" in *"LOCKSUITE_SETUP_OK:$UID_VAL"*) F1_OK=1 ;; *) F1_OK=0 ;; esac`,
        `printf 'LS_F1_RC=%s\\nLS_F1_OK=%s\\nLS_F1=%s\\n' "$F1_RC" "$F1_OK" "$F1_FLAT"`,
        `DPM_RC=1; DPM_OUT=""`,
        dpmBlock,
        `PUT1=$(settings --user "$UID_VAL" put secure user_setup_complete "$ORIG" 2>&1); PUT1_RC=$?`,
        `PUT1_FLAT=$(printf '%s' "$PUT1" | tr '\\r\\n' '  ')`,
        `F2=$(CLASSPATH="$DEX" app_process /system/bin com.locksuite.SetupHelper "$UID_VAL" 2>&1); F2_RC=$?`,
        `F2_FLAT=$(printf '%s' "$F2" | tr '\\r\\n' '  ')`,
        `case "$F2" in *"LOCKSUITE_SETUP_OK:$UID_VAL"*) F2_OK=1 ;; *) F2_OK=0 ;; esac`,
        `printf 'LS_RESTORE_PUT_RC=%s\\nLS_RESTORE_PUT=%s\\n' "$PUT1_RC" "$PUT1_FLAT"`,
        `printf 'LS_F2_RC=%s\\nLS_F2_OK=%s\\nLS_F2=%s\\n' "$F2_RC" "$F2_OK" "$F2_FLAT"`,
        `printf 'LS_DPM_RC=%s\\nLS_DPM_BEGIN\\n%s\\nLS_DPM_END\\n' "$DPM_RC" "$DPM_OUT"`,
        `rm -f "$DEX" 2>/dev/null || true`
    ].join('; ');
}

export function parseAtomicSetupBypassOutput(rawOutput) {
    const raw = String(rawOutput || '').replace(/\r/g, '');
    const getField = (name) => {
        const re = new RegExp(`^${name}=(.*)$`, 'm');
        const m = raw.match(re);
        return m ? m[1].trim() : '';
    };

    const orig = getField('LS_ORIG') || '1';
    const stageRaw = getField('LS_STAGE').toUpperCase();
    const dryPut = getField('LS_DRY_PUT');
    const dryHelper = getField('LS_DRY_H');
    const dryHelperOkField = getField('LS_DRY_H_OK');
    const put0 = getField('LS_PUT0');
    const f1 = getField('LS_F1');
    const f1OkField = getField('LS_F1_OK');
    const f2 = getField('LS_F2');
    const f2OkField = getField('LS_F2_OK');
    const restorePut = getField('LS_RESTORE_PUT');
    const restorePutRcStr = getField('LS_RESTORE_PUT_RC');
    const dpmRcStr = getField('LS_DPM_RC');
    const dpmRc = dpmRcStr !== '' ? parseInt(dpmRcStr, 10) : -1;

    let stage = 'unknown';
    if (stageRaw === 'DRY_PUT_FAIL') stage = 'dry_put_fail';
    else if (stageRaw === 'DRY_HELPER_FAIL') stage = 'dry_helper_fail';
    else if (stageRaw === 'PUT0_FAIL') stage = 'put0_fail';
    else if (stageRaw === 'HELPER_FAIL') stage = 'helper_fail';
    else if (stageRaw === 'DPM_ATTEMPTED') stage = 'dpm_attempted';

    let dpmOutput = '';
    const dpmMatch = raw.match(/LS_DPM_BEGIN\n([\s\S]*?)\nLS_DPM_END/);
    if (dpmMatch) {
        dpmOutput = dpmMatch[1].trim();
    }

    const dpmCode = stage === 'dpm_attempted' ? classifyDpmError(dpmOutput) : 'unknown';

    const restorePutHasError = /exception|error|denied|security/i.test(restorePut) ||
        (restorePutRcStr !== '' && parseInt(restorePutRcStr, 10) !== 0);
    const dryHelperOk = dryHelperOkField === '1' || dryHelper.includes('LOCKSUITE_SETUP_OK:');
    const f1Ok = f1OkField === '1' || f1.includes('LOCKSUITE_SETUP_OK:');
    const f2Ok = f2OkField === '1' || f2.includes('LOCKSUITE_SETUP_OK:');

    const touchedSetupState = !(stage === 'dry_put_fail' || stage === 'dry_helper_fail' || stage === 'put0_fail');
    const restoredOk = !touchedSetupState
        ? true
        : (f2Ok && !restorePutHasError);

    const isXiaomiSecurityBlock = (stage === 'dry_put_fail' || stage === 'put0_fail') &&
        /securityexception|permission|write_secure_settings|denied/i.test(raw);

    const ok = stage === 'dpm_attempted' &&
        (dpmCode === 'success' || dpmCode === 'owner_already_set');

    return {
        ok,
        orig,
        stage,
        dryPut,
        dryHelper,
        dryHelperOk,
        touchedSetupState,
        put0,
        f1,
        f1Ok,
        f2,
        f2Ok,
        restorePut,
        dpmRc,
        dpmOutput,
        dpmCode,
        restoredOk,
        isXiaomiSecurityBlock,
        rawOutput: raw.trim()
    };
}

export function mergeAccessibilityServices(currentVal, targetComponent) {
    const target = String(targetComponent || '').trim();
    if (!target) return String(currentVal || '').trim();

    const cur = String(currentVal || '').trim();
    if (!cur || cur.toLowerCase() === 'null') {
        return target;
    }

    const parts = cur.split(':').map(s => s.trim()).filter(s => s && s.toLowerCase() !== 'null');
    const aliases = new Set([target]);

    // If full format pkg/pkg.service.X, also recognize short format pkg/.service.X
    const slashIdx = target.indexOf('/');
    if (slashIdx > 0) {
        const pkg = target.slice(0, slashIdx);
        const cls = target.slice(slashIdx + 1);
        if (cls.startsWith(pkg + '.')) {
            aliases.add(`${pkg}/${cls.slice(pkg.length)}`);
        } else if (cls.startsWith('.')) {
            aliases.add(`${pkg}/${pkg}${cls}`);
        }
    }

    const alreadyPresent = parts.some(p => aliases.has(p));
    if (!alreadyPresent) {
        parts.push(target);
    }

    return parts.join(':');
}
