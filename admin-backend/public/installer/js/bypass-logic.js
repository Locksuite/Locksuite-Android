// Pure logic helpers for Android account bypass, secondary users, DPM errors,
// unlock detection, and accessibility merging (zero DOM/WebUSB dependencies).

export const VALID_PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$/;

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

export function shouldAttemptLevel3Reboot({
    sdkVersion = 0,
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
