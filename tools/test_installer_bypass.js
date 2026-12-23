'use strict';

const assert = require('assert');
const path = require('path');
const { pathToFileURL } = require('url');

async function main() {
    const modPath = path.resolve(__dirname, '../admin-backend/public/installer/js/bypass-logic.js');
    const logic = await import(pathToFileURL(modPath).href);

    let passed = 0;
    function test(name, fn) {
        fn();
        passed++;
        console.log(`  PASS: ${name}`);
    }

    console.log('Testing bypass-logic.js...');

    // 1. parseUsersOutput
    test('parseUsersOutput single primary user', () => {
        const raw = 'Users:\n\tUserInfo{0:Owner:c13} running\n';
        const res = logic.parseUsersOutput(raw);
        assert.strictEqual(res.allUsers.length, 1);
        assert.strictEqual(res.secondaryUsers.length, 0);
        assert.strictEqual(res.allUsers[0].isPrimary, true);
    });

    test('parseUsersOutput detects Dual Messenger, Work Profile, Secure Folder, Private Space', () => {
        const raw = [
            'Users:',
            '  UserInfo{0:Owner:4c13} running',
            '  UserInfo{10:Work profile:1030} running',
            '  UserInfo{95:DUAL_APP:20001010} running',
            '  UserInfo{150:Secure Folder:10001030} running',
            '  UserInfo{11:Private space:1010} running',
            '  UserInfo{12:Test:400} pre-created'
        ].join('\n');
        const res = logic.parseUsersOutput(raw);
        assert.strictEqual(res.allUsers.length, 6);
        assert.strictEqual(res.secondaryUsers.length, 4);
        const byId = Object.fromEntries(res.secondaryUsers.map(u => [u.id, u]));
        assert.strictEqual(byId[10].isWorkProfile, true);
        assert.strictEqual(byId[95].isDualMessenger, true);
        assert.strictEqual(byId[150].isSecureFolder, true);
        assert.strictEqual(byId[11].isPrivateSpace, true);
        assert.strictEqual(byId[12], undefined);
    });

    // 2. parseQueryServicesPackages & parsePackageListOutput
    test('parseQueryServicesPackages extracts unique valid package names', () => {
        const raw = `
            ServiceInfo:
              packageName=com.google.android.gms
            ServiceInfo:
              packageName=org.telegram.messenger
            ServiceInfo:
              packageName=com.google.android.gms
            ServiceInfo:
              packageName=invalid_no_dot
            ServiceInfo:
              packageName=com.whatsapp.w4b
        `;
        const pkgs = logic.parseQueryServicesPackages(raw);
        assert.deepStrictEqual(pkgs, [
            'com.google.android.gms',
            'org.telegram.messenger',
            'com.whatsapp.w4b'
        ]);
    });

    test('parsePackageListOutput parses package: lines cleanly', () => {
        const raw = 'package:com.google.android.gms\r\npackage:com.whatsapp\nnoise\npackage:badpkg\n';
        const set = logic.parsePackageListOutput(raw);
        assert.strictEqual(set.has('com.google.android.gms'), true);
        assert.strictEqual(set.has('com.whatsapp'), true);
        assert.strictEqual(set.has('badpkg'), false);
        assert.strictEqual(set.size, 2);
    });

    // 3. buildBypassPlan
    const protectedList = [
        'com.android.settings',
        'com.android.systemui',
        'android',
        'com.android.phone',
        'com.xiaomi.account',
        'com.xiaomi.finddevice',
        'com.google.android.inputmethod.latin',
        'com.samsung.android.honeyboard',
        'com.ejemplo.locksuite'
    ];

    test('buildBypassPlan includes WhatsApp and query-services apps, protects system/Xiaomi/keyboards/LockSuite', () => {
        const plan = logic.buildBypassPlan({
            activeAccounts: [
                { name: 'user@gmail.com', type: 'com.google' },
                { name: 'wa', type: 'com.whatsapp' },
                { name: 'mi', type: 'com.xiaomi' },
                { name: 'work', type: 'com.microsoft.workaccount' }
            ],
            authMap: new Map([['com.google', 'com.google.android.gms']]),
            queryServicePackages: [
                'com.google.android.gms',
                'com.whatsapp',
                'org.telegram.messenger',
                'com.xiaomi.account',
                'com.google.android.inputmethod.latin',
                'com.ejemplo.locksuite',
                'com.already.disabled'
            ],
            enabledPackages: new Set([
                'com.google.android.gms',
                'com.google.android.gsf',
                'com.google.android.gm',
                'com.android.vending',
                'com.whatsapp',
                'org.telegram.messenger',
                'com.xiaomi.account',
                'com.google.android.inputmethod.latin',
                'com.ejemplo.locksuite'
            ]),
            installedPackages: new Set([
                'com.google.android.gms',
                'com.google.android.gsf',
                'com.google.android.gm',
                'com.android.vending',
                'com.whatsapp',
                'org.telegram.messenger',
                'com.xiaomi.account',
                'com.already.disabled',
                'com.google.android.inputmethod.latin',
                'com.ejemplo.locksuite'
            ]),
            protectedPackages: protectedList,
            accountPkgMap: { 'com.google': 'com.google.android.gms', 'com.whatsapp': 'com.whatsapp' },
            knownOffenders: ['com.facebook.katana'],
            manufacturer: 'Xiaomi'
        });

        assert.strictEqual(plan.isXiaomiDevice, true);
        assert.strictEqual(plan.hasXiaomiAccount, true);
        assert.strictEqual(plan.hasGoogleAccount, true);
        assert.strictEqual(plan.packagesToDisable.includes('com.whatsapp'), true);
        assert.strictEqual(plan.packagesToDisable.includes('org.telegram.messenger'), true);
        assert.strictEqual(plan.packagesToDisable.includes('com.google.android.gms'), true);
        assert.strictEqual(plan.packagesToDisable.includes('com.android.vending'), true);
        // Must exclude protected and already-disabled
        assert.strictEqual(plan.packagesToDisable.includes('com.xiaomi.account'), false);
        assert.strictEqual(plan.packagesToDisable.includes('com.google.android.inputmethod.latin'), false);
        assert.strictEqual(plan.packagesToDisable.includes('com.ejemplo.locksuite'), false);
        assert.strictEqual(plan.packagesToDisable.includes('com.already.disabled'), false);
        // queryServicePackages provided -> knownOffenders not blindly added
        assert.strictEqual(plan.packagesToDisable.includes('com.facebook.katana'), false);
        // Unbypassable accounts detected
        assert.strictEqual(plan.unbypassableAccounts.length, 2);
        assert.strictEqual(plan.activeAccountPackages.includes('com.whatsapp'), true);
        assert.strictEqual(plan.activeAccountPackages.includes('com.google.android.gms'), true);
    });

    test('buildBypassPlan adds Samsung companions and uses knownOffenders fallback when query-services empty', () => {
        const plan = logic.buildBypassPlan({
            activeAccounts: [{ name: 's@samsung.com', type: 'com.osp.app.signin' }],
            authMap: new Map(),
            queryServicePackages: [],
            enabledPackages: new Set([
                'com.osp.app.signin',
                'com.samsung.android.mobileservice',
                'com.samsung.android.scloud',
                'com.facebook.katana'
            ]),
            installedPackages: new Set([
                'com.osp.app.signin',
                'com.samsung.android.mobileservice',
                'com.samsung.android.scloud',
                'com.facebook.katana'
            ]),
            protectedPackages: protectedList,
            accountPkgMap: { 'com.osp.app.signin': 'com.samsung.android.mobileservice' },
            knownOffenders: ['com.facebook.katana'],
            manufacturer: 'samsung'
        });
        assert.strictEqual(plan.hasSamsungAccount, true);
        assert.strictEqual(plan.isXiaomiDevice, false);
        assert.strictEqual(plan.packagesToDisable.includes('com.osp.app.signin'), true);
        assert.strictEqual(plan.packagesToDisable.includes('com.samsung.android.scloud'), true);
        assert.strictEqual(plan.packagesToDisable.includes('com.facebook.katana'), true);
    });

    // 4. classifyDpmError
    test('classifyDpmError classifies all DPM responses accurately', () => {
        assert.strictEqual(logic.classifyDpmError('Success: Device owner set to package com.ejemplo.locksuite'), 'success');
        assert.strictEqual(logic.classifyDpmError('java.lang.IllegalStateException: Trying to set the device owner, but device owner is already set.'), 'owner_already_set');
        assert.strictEqual(logic.classifyDpmError('java.lang.IllegalStateException: Not allowed to set the device owner because there are already some accounts on the device.'), 'accounts_present');
        assert.strictEqual(logic.classifyDpmError('java.lang.IllegalStateException: Not allowed to set the device owner because there are already several users on the device'), 'multiple_users');
        assert.strictEqual(logic.classifyDpmError('java.lang.IllegalArgumentException: Unknown admin: ComponentInfo{...}'), 'unknown_admin');
        assert.strictEqual(logic.classifyDpmError('java.lang.SecurityException: Neither user 2000 nor current process has permission'), 'security_restriction');
        assert.strictEqual(logic.classifyDpmError(''), 'unknown');
    });

    // 5. isDeviceUnlockedFromDumps
    test('isDeviceUnlockedFromDumps detects locked and unlocked states', () => {
        assert.strictEqual(logic.isDeviceUnlockedFromDumps('', ''), false);
        assert.strictEqual(logic.isDeviceUnlockedFromDumps('isStatusBarKeyguard=true\nmDreamingLockscreen=false'), false);
        assert.strictEqual(logic.isDeviceUnlockedFromDumps('mShowingLockscreen=true'), false);
        assert.strictEqual(
            logic.isDeviceUnlockedFromDumps('isStatusBarKeyguard=false', 'UserInfo{0:Owner:4c13} RUNNING_LOCKED'),
            false
        );
        assert.strictEqual(
            logic.isDeviceUnlockedFromDumps('isStatusBarKeyguard=false\nmDreamingLockscreen=false', 'UserInfo{0:Owner:4c13} RUNNING_UNLOCKED'),
            true
        );
    });

    // 6. shouldAttemptLevel3Reboot
    test('shouldAttemptLevel3Reboot enforces SDK, toggle, disabled count, and OEM block rules', () => {
        // SDK 33 should NOT reboot
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 33,
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gms'],
                skippedPackages: [],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: false, reason: 'pre_android_14', blockingSkipped: [] }
        );

        // User disabled reboot
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 34,
                allowAutoReboot: false,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gms'],
                skippedPackages: [],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: false, reason: 'reboot_disabled_by_user', blockingSkipped: [] }
        );

        // Nothing disabled
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 35,
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: [],
                skippedPackages: ['com.google.android.gms'],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: false, reason: 'nothing_disabled', blockingSkipped: [] }
        );

        // Active account authenticator blocked by OEM
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 35,
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gm'],
                skippedPackages: ['com.google.android.gms'],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: false, reason: 'active_authenticator_blocked_by_oem', blockingSkipped: ['com.google.android.gms'] }
        );

        // Android 14 (SDK 34) and Android 15 (SDK 35) with unrelated skipped package should reboot
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 34,
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gms'],
                skippedPackages: ['com.some.unrelated.oem'],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: true, reason: 'android_14_plus_account_cache', blockingSkipped: [] }
        );

        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 35,
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gms'],
                skippedPackages: ['com.some.unrelated.oem'],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: true, reason: 'android_14_plus_account_cache', blockingSkipped: [] }
        );

        // Android 16+ (SDK 36) is patched via CVE-2025-48633 -> must NOT reboot
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 36,
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gms'],
                skippedPackages: [],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: false, reason: 'android_16_patched_cve_2025_48633', blockingSkipped: [] }
        );
    });

    // 7. mergeAccessibilityServices
    test('mergeAccessibilityServices preserves existing services and is idempotent', () => {
        const target = 'com.ejemplo.locksuite/com.ejemplo.locksuite.service.LockSuiteAccessibilityService';
        assert.strictEqual(logic.mergeAccessibilityServices('', target), target);
        assert.strictEqual(logic.mergeAccessibilityServices('null', target), target);
        assert.strictEqual(
            logic.mergeAccessibilityServices('com.other/.MyService', target),
            `com.other/.MyService:${target}`
        );
        // Already present (full form)
        assert.strictEqual(
            logic.mergeAccessibilityServices(`com.other/.MyService:${target}`, target),
            `com.other/.MyService:${target}`
        );
        // Already present (short form)
        const shortForm = 'com.ejemplo.locksuite/.service.LockSuiteAccessibilityService';
        assert.strictEqual(
            logic.mergeAccessibilityServices(`com.other/.MyService:${shortForm}`, target),
            `com.other/.MyService:${shortForm}`
        );
    });

    // 8. escapeHtml
    test('escapeHtml escapes dangerous HTML characters', () => {
        assert.strictEqual(
            logic.escapeHtml('<script>"x" & \'y\'</script>'),
            '&lt;script&gt;&quot;x&quot; &amp; &#39;y&#39;&lt;/script&gt;'
        );
    });

    console.log(`\nAll ${passed} bypass-logic tests passed!`);
}

main().catch(err => {
    console.error('TEST FAILED:', err);
    process.exit(1);
});
