'use strict';

const assert = require('assert');
const { spawnSync } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { pathToFileURL } = require('url');

function findPosixSh() {
    const candidates = [
        'sh',
        'C:\\Users\\israe\\AppData\\Local\\hermes\\git\\bin\\sh.exe',
        'C:\\Program Files\\Git\\bin\\sh.exe',
        'C:\\Program Files (x86)\\Git\\bin\\sh.exe'
    ];
    for (const cand of candidates) {
        const res = spawnSync(cand, ['-c', 'echo ok'], { encoding: 'utf8' });
        if (!res.error && res.status === 0 && (res.stdout || '').trim() === 'ok') {
            return cand;
        }
    }
    return null;
}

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
        assert.strictEqual(logic.classifyDpmError("java.lang.RuntimeException: Can't set package ComponentInfo{com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver} as device owner."), 'cant_set_owner');
        assert.strictEqual(logic.classifyDpmError('Cannot set com.ejemplo.locksuite as device owner.'), 'cant_set_owner');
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

    // 9. isCve202548633Patched
    test('isCve202548633Patched detects Android 16+ and backports >= 2025-12-01 on SDK 33-35', () => {
        assert.strictEqual(logic.isCve202548633Patched(32, '2026-01-01'), false);
        assert.strictEqual(logic.isCve202548633Patched(33, '2025-11-05'), false);
        assert.strictEqual(logic.isCve202548633Patched(34, '2025-11-01'), false);
        assert.strictEqual(logic.isCve202548633Patched(35, '2025-11-30'), false);
        assert.strictEqual(logic.isCve202548633Patched(33, '2025-12-01'), true);
        assert.strictEqual(logic.isCve202548633Patched(34, '2025-12-05'), true);
        assert.strictEqual(logic.isCve202548633Patched(35, '2026-02-01'), true);
        assert.strictEqual(logic.isCve202548633Patched(36, ''), true);
        assert.strictEqual(logic.isCve202548633Patched(37, ''), true);
    });

    // 10. canUseSetupStateBypass
    test('canUseSetupStateBypass enables Android 12+ (SDK >= 31) only', () => {
        assert.strictEqual(logic.canUseSetupStateBypass(30), false);
        assert.strictEqual(logic.canUseSetupStateBypass(29), false);
        assert.strictEqual(logic.canUseSetupStateBypass(31), true);
        assert.strictEqual(logic.canUseSetupStateBypass(34), true);
        assert.strictEqual(logic.canUseSetupStateBypass(36), true);
        assert.strictEqual(logic.canUseSetupStateBypass(37), true);
    });

    // 11. shouldAttemptLevel3Reboot respects security_patch backport
    test('shouldAttemptLevel3Reboot blocks reboot when SDK 34/35 has patch >= 2025-12-01', () => {
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 34,
                securityPatch: '2025-12-01',
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gms'],
                skippedPackages: [],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: false, reason: 'security_patch_cve_2025_48633', blockingSkipped: [] }
        );
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 35,
                securityPatch: '2026-01-05',
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gms'],
                skippedPackages: [],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: false, reason: 'security_patch_cve_2025_48633', blockingSkipped: [] }
        );
        assert.deepStrictEqual(
            logic.shouldAttemptLevel3Reboot({
                sdkVersion: 35,
                securityPatch: '2025-11-01',
                allowAutoReboot: true,
                dpmErrorCode: 'accounts_present',
                disabledPackages: ['com.google.android.gms'],
                skippedPackages: [],
                activeAccountPackages: ['com.google.android.gms']
            }),
            { shouldReboot: true, reason: 'android_14_plus_account_cache', blockingSkipped: [] }
        );
    });

    // 12. buildAtomicSetupBypassCommand
    test('buildAtomicSetupBypassCommand builds safe atomic shell transaction and rejects bad input', () => {
        const cmd = logic.buildAtomicSetupBypassCommand({
            dexPath: '/data/local/tmp/.locksuite_setup_helper.dex',
            targetPackage: 'com.ejemplo.locksuite',
            deviceAdmin: '.receiver.DeviceAdminReceiver',
            userId: 0
        });
        assert.ok(cmd.includes("trap '' HUP"));
        assert.ok(cmd.includes('settings --user "$UID_VAL" get secure user_setup_complete'));
        assert.ok(cmd.includes('settings --user "$UID_VAL" put secure user_setup_complete 0'));
        assert.ok(cmd.includes('settings --user "$UID_VAL" put secure user_setup_complete "$ORIG"'));
        assert.ok(cmd.includes('[ "$ORIG" = "0" ] || ORIG="1"'));
        assert.ok(cmd.includes('CLASSPATH="$DEX" app_process /system/bin com.locksuite.SetupHelper "$UID_VAL"'));
        assert.ok(cmd.includes('LOCKSUITE_SETUP_OK:$UID_VAL'));
        assert.ok(cmd.includes('rm -f "$DEX"'));
        assert.ok(cmd.includes('com.ejemplo.locksuite/.receiver.DeviceAdminReceiver'));
        assert.ok(cmd.includes('com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver'));

        assert.throws(() => logic.buildAtomicSetupBypassCommand({
            dexPath: '/data/local/tmp/bad;rm -rf /',
            targetPackage: 'com.ejemplo.locksuite',
            deviceAdmin: '.receiver.DeviceAdminReceiver'
        }));
        assert.throws(() => logic.buildAtomicSetupBypassCommand({
            dexPath: '/data/local/tmp/.ok.dex',
            targetPackage: 'bad pkg',
            deviceAdmin: '.receiver.DeviceAdminReceiver'
        }));
        assert.throws(() => logic.buildAtomicSetupBypassCommand({
            dexPath: '/data/local/tmp/.ok.dex',
            targetPackage: 'com.ejemplo.locksuite',
            deviceAdmin: '.bad$(id)'
        }));
        assert.throws(() => logic.buildAtomicSetupBypassCommand({
            dexPath: '/data/local/tmp/.ok.dex',
            targetPackage: 'com.ejemplo.locksuite',
            deviceAdmin: '.receiver.DeviceAdminReceiver',
            userId: -1
        }));
    });

    // 13. parseAtomicSetupBypassOutput
    test('parseAtomicSetupBypassOutput handles success, Xiaomi block, helper failure, accounts error, and broken restore', () => {
        const okOut = [
            'LS_ORIG=1',
            'LS_PUT0_RC=0',
            'LS_PUT0=',
            'LS_F1_RC=0',
            'LS_F1=LOCKSUITE_SETUP_OK:0',
            'LS_STAGE=DPM_ATTEMPTED',
            'LS_RESTORE_PUT_RC=0',
            'LS_RESTORE_PUT=',
            'LS_F2_RC=0',
            'LS_F2=LOCKSUITE_SETUP_OK:0',
            'LS_DPM_RC=0',
            'LS_DPM_BEGIN',
            'Success: Device owner set to package com.ejemplo.locksuite',
            'LS_DPM_END'
        ].join('\n');
        const pOk = logic.parseAtomicSetupBypassOutput(okOut);
        assert.strictEqual(pOk.ok, true);
        assert.strictEqual(pOk.stage, 'dpm_attempted');
        assert.strictEqual(pOk.dpmCode, 'success');
        assert.strictEqual(pOk.restoredOk, true);
        assert.strictEqual(pOk.isXiaomiSecurityBlock, false);

        const xiaomiOut = [
            'LS_ORIG=1',
            'LS_PUT0_RC=255',
            'LS_PUT0=Exception occurred while executing: java.lang.SecurityException: Permission denial: writing to settings requires:android.permission.WRITE_SECURE_SETTINGS',
            'LS_STAGE=PUT0_FAIL'
        ].join('\n');
        const pXiaomi = logic.parseAtomicSetupBypassOutput(xiaomiOut);
        assert.strictEqual(pXiaomi.ok, false);
        assert.strictEqual(pXiaomi.stage, 'put0_fail');
        assert.strictEqual(pXiaomi.restoredOk, true);
        assert.strictEqual(pXiaomi.isXiaomiSecurityBlock, true);

        const helperFailOut = [
            'LS_ORIG=1',
            'LS_PUT0_RC=0',
            'LS_PUT0=',
            'LS_F1_RC=1',
            'LS_F1=LOCKSUITE_SETUP_ERR:java.lang.SecurityException:denied',
            'LS_STAGE=HELPER_FAIL',
            'LS_RESTORE_PUT_RC=0',
            'LS_RESTORE_PUT=',
            'LS_F2_RC=0',
            'LS_F2=LOCKSUITE_SETUP_OK:0',
            'LS_DPM_RC=1',
            'LS_DPM_BEGIN',
            '',
            'LS_DPM_END'
        ].join('\n');
        const pHelper = logic.parseAtomicSetupBypassOutput(helperFailOut);
        assert.strictEqual(pHelper.ok, false);
        assert.strictEqual(pHelper.stage, 'helper_fail');
        assert.strictEqual(pHelper.restoredOk, true);

        const accountsOut = [
            'LS_ORIG=1',
            'LS_PUT0_RC=0',
            'LS_PUT0=',
            'LS_F1_RC=0',
            'LS_F1=LOCKSUITE_SETUP_OK:0',
            'LS_STAGE=DPM_ATTEMPTED',
            'LS_RESTORE_PUT_RC=0',
            'LS_RESTORE_PUT=',
            'LS_F2_RC=1',
            'LS_F2=LOCKSUITE_SETUP_ERR:DeadObject',
            'LS_DPM_RC=1',
            'LS_DPM_BEGIN',
            'java.lang.IllegalStateException: Not allowed to set the device owner because there are already some accounts on the device.',
            'LS_DPM_END'
        ].join('\n');
        const pAcc = logic.parseAtomicSetupBypassOutput(accountsOut);
        assert.strictEqual(pAcc.ok, false);
        assert.strictEqual(pAcc.dpmCode, 'accounts_present');
        assert.strictEqual(pAcc.restoredOk, false);
    });

    // 14. POSIX sh syntax validation + simulated end-to-end execution of atomic command
    const shBin = findPosixSh();
    if (!shBin) {
        throw new Error('No POSIX sh binary found to validate buildAtomicSetupBypassCommand()');
    }

    test('buildAtomicSetupBypassCommand passes static lint and real POSIX sh -n', () => {
        const cmd = logic.buildAtomicSetupBypassCommand({
            dexPath: '/data/local/tmp/.locksuite_setup_helper.dex',
            targetPackage: 'com.ejemplo.locksuite',
            deviceAdmin: '.receiver.DeviceAdminReceiver',
            userId: 0
        });
        assert.ok(!/\b(then|else|do)\s*;/.test(cmd), `Invalid POSIX syntax token (then;/else;/do;) in: ${cmd}`);
        const syntaxRes = spawnSync(shBin, ['-n'], { input: cmd, encoding: 'utf8' });
        assert.strictEqual(
            syntaxRes.status,
            0,
            `sh -n failed (exit ${syntaxRes.status}): ${syntaxRes.stderr || syntaxRes.stdout}`
        );
    });

    function runAtomicWithStubs(stubFunctions) {
        const cmd = logic.buildAtomicSetupBypassCommand({
            dexPath: '/data/local/tmp/.locksuite_setup_helper.dex',
            targetPackage: 'com.ejemplo.locksuite',
            deviceAdmin: '.receiver.DeviceAdminReceiver',
            userId: 0
        });
        const script = `${stubFunctions}\n${cmd}\n`;
        const res = spawnSync(shBin, ['-c', script], { encoding: 'utf8' });
        assert.strictEqual(res.status, 0, `Simulated sh exited ${res.status}: ${res.stderr}\n${res.stdout}`);
        return logic.parseAtomicSetupBypassOutput(`${res.stdout || ''}\n${res.stderr || ''}`);
    }

    test('atomic Setup-State command runs Dry-Run (put ORIG + helper) before put 0 on happy path', () => {
        const parsed = runAtomicWithStubs(`
            chmod() { return 0; }
            rm() { return 0; }
            settings() {
                if [ "$3" = "get" ]; then echo "1"; return 0; fi
                printf 'LS_TRACE_SETTINGS=%s\\n' "$5"
                return 0;
            }
            app_process() {
                echo "LOCKSUITE_SETUP_OK:$3"
                return 0
            }
            dpm() {
                echo "Success: Device owner set to package com.ejemplo.locksuite"
                return 0
            }
        `);
        assert.strictEqual(parsed.ok, true);
        assert.strictEqual(parsed.stage, 'dpm_attempted');
        assert.strictEqual(parsed.dpmCode, 'success');
        assert.strictEqual(parsed.dryHelperOk, true);
        assert.strictEqual(parsed.touchedSetupState, true);
        assert.strictEqual(parsed.f1Ok, true);
        assert.strictEqual(parsed.f2Ok, true);
        assert.strictEqual(parsed.restoredOk, true);
        assert.ok(parsed.rawOutput.indexOf('LS_DRY_PUT_RC=0') < parsed.rawOutput.indexOf('LS_PUT0_RC=0'));
        assert.ok(parsed.rawOutput.indexOf('LS_DRY_H_OK=1') < parsed.rawOutput.indexOf('LS_PUT0_RC=0'));
    });

    test('atomic Setup-State command aborts in Dry-Run DRY_PUT_FAIL (Xiaomi) without touching put 0 or app_process', () => {
        const parsed = runAtomicWithStubs(`
            chmod() { return 0; }
            rm() { return 0; }
            settings() {
                if [ "$3" = "get" ]; then echo "1"; return 0; fi
                if [ "$5" = "0" ]; then echo "FORBIDDEN_PUT0" >&2; return 99; fi
                echo "java.lang.SecurityException: Permission denial: writing to settings requires:android.permission.WRITE_SECURE_SETTINGS" >&2
                return 255;
            }
            app_process() { echo "FORBIDDEN_HELPER" >&2; return 99; }
            dpm() { echo "FORBIDDEN_DPM" >&2; return 99; }
        `);
        assert.strictEqual(parsed.ok, false);
        assert.strictEqual(parsed.stage, 'dry_put_fail');
        assert.strictEqual(parsed.isXiaomiSecurityBlock, true);
        assert.strictEqual(parsed.touchedSetupState, false);
        assert.strictEqual(parsed.restoredOk, true);
        assert.ok(!parsed.rawOutput.includes('FORBIDDEN_PUT0'));
        assert.ok(!parsed.rawOutput.includes('FORBIDDEN_HELPER'));
        assert.ok(!parsed.rawOutput.includes('FORBIDDEN_DPM'));
    });

    test('atomic Setup-State command aborts in Dry-Run DRY_HELPER_FAIL (Knox/future patch) without touching put 0 or dpm', () => {
        const parsed = runAtomicWithStubs(`
            chmod() { return 0; }
            rm() { return 0; }
            settings() {
                if [ "$3" = "get" ]; then echo "1"; return 0; fi
                if [ "$5" = "0" ]; then echo "FORBIDDEN_PUT0" >&2; return 99; fi
                return 0;
            }
            app_process() {
                echo "LOCKSUITE_SETUP_ERR:java.lang.SecurityException:blocked by OEM" >&2
                return 1
            }
            dpm() { echo "FORBIDDEN_DPM" >&2; return 99; }
        `);
        assert.strictEqual(parsed.ok, false);
        assert.strictEqual(parsed.stage, 'dry_helper_fail');
        assert.strictEqual(parsed.dryHelperOk, false);
        assert.strictEqual(parsed.touchedSetupState, false);
        assert.strictEqual(parsed.restoredOk, true);
        assert.ok(!parsed.rawOutput.includes('FORBIDDEN_PUT0'));
        assert.ok(!parsed.rawOutput.includes('FORBIDDEN_DPM'));
    });

    test('atomic Setup-State command handles multiline ART warnings on Dry-Run, F1 and F2', () => {
        const parsed = runAtomicWithStubs(`
            chmod() { return 0; }
            rm() { return 0; }
            settings() {
                if [ "$3" = "get" ]; then echo "1"; return 0; fi
                return 0;
            }
            app_process() {
                echo "WARNING: linker warning line 1" >&2
                echo "WARNING: ART dex2oat note line 2" >&2
                echo "LOCKSUITE_SETUP_OK:$3"
                return 0
            }
            dpm() {
                echo "Success: Device owner set to package com.ejemplo.locksuite"
                return 0
            }
        `);
        assert.strictEqual(parsed.ok, true);
        assert.strictEqual(parsed.dryHelperOk, true);
        assert.strictEqual(parsed.f1Ok, true);
        assert.strictEqual(parsed.f2Ok, true);
        assert.strictEqual(parsed.restoredOk, true);
    });

    test('atomic Setup-State command restores user_setup_complete on transient live F1 failure after Dry-Run passes', () => {
        const parsed = runAtomicWithStubs(`
            COUNT_FILE="/tmp/ls_helper_cnt_$$"
            echo 0 > "$COUNT_FILE"
            trap 'command rm -f "$COUNT_FILE"' EXIT
            chmod() { return 0; }
            rm() { return 0; }
            settings() {
                if [ "$3" = "get" ]; then echo "1"; return 0; fi
                return 0;
            }
            app_process() {
                C=$(cat "$COUNT_FILE")
                C=$((C + 1))
                echo "$C" > "$COUNT_FILE"
                if [ "$C" -eq 2 ]; then
                    echo "LOCKSUITE_SETUP_ERR:java.lang.SecurityException:denied" >&2
                    return 1
                fi
                echo "LOCKSUITE_SETUP_OK:$3"
                return 0
            }
            dpm() {
                echo "SHOULD_NOT_RUN"
                return 0
            }
        `);
        assert.strictEqual(parsed.ok, false);
        assert.strictEqual(parsed.stage, 'helper_fail');
        assert.strictEqual(parsed.dryHelperOk, true);
        assert.strictEqual(parsed.f1Ok, false);
        assert.strictEqual(parsed.f2Ok, true);
        assert.strictEqual(parsed.touchedSetupState, true);
        assert.strictEqual(parsed.restoredOk, true);
        assert.ok(!parsed.dpmOutput.includes('SHOULD_NOT_RUN'));
    });

    test('atomic Setup-State command retries full component on Unknown admin', () => {
        const parsed = runAtomicWithStubs(`
            chmod() { return 0; }
            rm() { return 0; }
            settings() {
                if [ "$3" = "get" ]; then echo "1"; return 0; fi
                return 0;
            }
            app_process() { echo "LOCKSUITE_SETUP_OK:$3"; return 0; }
            dpm() {
                case "$4" in
                    */.receiver.DeviceAdminReceiver) echo "Unknown admin: $4"; return 1 ;;
                    */com.ejemplo.locksuite.receiver.DeviceAdminReceiver) echo "Success: Device owner set to package com.ejemplo.locksuite"; return 0 ;;
                esac
                return 1
            }
        `);
        assert.strictEqual(parsed.ok, true);
        assert.strictEqual(parsed.dpmCode, 'success');
        assert.strictEqual(parsed.restoredOk, true);
    });

    test('atomic Setup-State command falls back to cmd device_policy when dpm is missing', () => {
        const parsed = runAtomicWithStubs(`
            chmod() { return 0; }
            rm() { return 0; }
            settings() {
                if [ "$3" = "get" ]; then echo "1"; return 0; fi
                return 0;
            }
            app_process() { echo "LOCKSUITE_SETUP_OK:$3"; return 0; }
            dpm() { echo "dpm: not found" >&2; return 127; }
            cmd() {
                if [ "$1" = "device_policy" ] && [ "$2" = "set-device-owner" ]; then
                    echo "Success: Device owner set to package com.ejemplo.locksuite"
                    return 0
                fi
                return 1
            }
        `);
        assert.strictEqual(parsed.ok, true);
        assert.strictEqual(parsed.dpmCode, 'success');
        assert.strictEqual(parsed.restoredOk, true);
    });

    test('parseAtomicSetupBypassOutput preserves rawOutput on unexpected shell failure', () => {
        const p = logic.parseAtomicSetupBypassOutput('unexpected shell failure');
        assert.strictEqual(p.ok, false);
        assert.strictEqual(p.stage, 'unknown');
        assert.strictEqual(p.rawOutput, 'unexpected shell failure');
    });

    // 14b. Kill-switch compatibility evaluator
    test('evaluateSetupStateCompatibility enforces SDK, global kill-switch, manufacturer, patch range, and ignores empty rules', () => {
        assert.deepStrictEqual(
            logic.evaluateSetupStateCompatibility({ sdkVersion: 30, securityPatch: '2025-10-01', manufacturer: 'Google' }),
            { allowed: false, reason: 'sdk_too_low', ruleId: '' }
        );
        assert.deepStrictEqual(
            logic.evaluateSetupStateCompatibility({ sdkVersion: 36, securityPatch: '2026-01-01', manufacturer: 'Google', compatConfig: null }),
            { allowed: true, reason: 'allowed', ruleId: '' }
        );
        assert.deepStrictEqual(
            logic.evaluateSetupStateCompatibility({
                sdkVersion: 36,
                securityPatch: '2026-01-01',
                manufacturer: 'Google',
                compatConfig: { setupStateEnabled: false, minSdk: 31, blockedRules: [] }
            }),
            { allowed: false, reason: 'disabled_by_kill_switch', ruleId: 'global' }
        );
        const cfg = {
            setupStateEnabled: true,
            minSdk: 31,
            blockedRules: [
                { id: 'empty-ignored' },
                {
                    id: 'samsung-mar-2027',
                    manufacturer: ['Samsung'],
                    minSdk: 36,
                    minSecurityPatch: '2027-03-01',
                    reason: 'knox_patch_blocked'
                }
            ]
        };
        assert.strictEqual(
            logic.evaluateSetupStateCompatibility({ sdkVersion: 36, securityPatch: '2027-03-05', manufacturer: 'samsung', compatConfig: cfg }).allowed,
            false
        );
        assert.strictEqual(
            logic.evaluateSetupStateCompatibility({ sdkVersion: 36, securityPatch: '2027-03-05', manufacturer: 'samsung', compatConfig: cfg }).ruleId,
            'samsung-mar-2027'
        );
        assert.strictEqual(
            logic.evaluateSetupStateCompatibility({ sdkVersion: 36, securityPatch: '2026-12-01', manufacturer: 'samsung', compatConfig: cfg }).allowed,
            true
        );
        assert.strictEqual(
            logic.evaluateSetupStateCompatibility({ sdkVersion: 36, securityPatch: '2027-03-05', manufacturer: 'Google', compatConfig: cfg }).allowed,
            true
        );
    });

    // 14c. setup-compat.json schema and webadb.js fixes
    test('setup-compat.json has valid schema and webadb.js contains sendQueue + seq chaining fixes', () => {
        const compatPath = path.resolve(__dirname, '../admin-backend/public/installer/setup-compat.json');
        const compat = JSON.parse(fs.readFileSync(compatPath, 'utf8'));
        assert.strictEqual(typeof compat.setupStateEnabled, 'boolean');
        assert.strictEqual(compat.setupStateEnabled, true);
        assert.strictEqual(Number.isInteger(compat.minSdk) && compat.minSdk >= 31, true);
        assert.strictEqual(Array.isArray(compat.blockedRules), true);

        const webadbPath = path.resolve(__dirname, '../admin-backend/public/installer/js/webadb.js');
        const webadbSrc = fs.readFileSync(webadbPath, 'utf8');
        assert.ok(webadbSrc.includes('this._sendQueue = Promise.resolve();'), 'webadb.js missing _sendQueue');
        assert.ok(webadbSrc.includes('return this.device.close();'), 'webadb.js close() should return promise');
        assert.ok(webadbSrc.includes('seq = seq.then(() => device.send(data));'), 'webadb.js missing seq chaining');
        assert.ok(webadbSrc.includes('message.data.byteOffset !== 0'), 'webadb.js missing ArrayBufferView slicing');
    });

    // 15. ES module cache-busting consistency across installer
    test('installer index.html and JS imports all share uniform ?v=2.2.2 cache tag', () => {
        const installerDir = path.resolve(__dirname, '../admin-backend/public/installer');
        const expectedVer = 'v=2.2.2';
        const indexHtml = fs.readFileSync(path.join(installerDir, 'index.html'), 'utf8');
        assert.ok(indexHtml.includes(`css/styles.css?${expectedVer}`), 'index.html missing styles.css?v=2.2.2');
        assert.ok(indexHtml.includes(`js/webadb.js?${expectedVer}`), 'index.html missing webadb.js?v=2.2.2');
        assert.ok(indexHtml.includes(`js/main.js?${expectedVer}`), 'index.html missing main.js?v=2.2.2');

        const jsDir = path.join(installerDir, 'js');
        const importRe = /from\s+['"](\.\/[^'"]+\.js(?:\?[^'"]*)?)['"]/g;
        for (const file of fs.readdirSync(jsDir).filter(f => f.endsWith('.js'))) {
            const content = fs.readFileSync(path.join(jsDir, file), 'utf8');
            let m;
            while ((m = importRe.exec(content)) !== null) {
                assert.ok(
                    m[1].endsWith(`?${expectedVer}`),
                    `${file} import '${m[1]}' is missing '?${expectedVer}'`
                );
            }
        }
    });

    // 16. Embedded SetupHelper DEX integrity
    const dexModPath = path.resolve(__dirname, '../admin-backend/public/installer/js/setup-helper-dex.js');
    const dexFilePath = path.resolve(__dirname, '../admin-backend/public/installer/assets/setup-helper.dex');
    const dexMod = await import(pathToFileURL(dexModPath).href);
    test('setup-helper-dex.js matches assets/setup-helper.dex header, size, and SHA-256', () => {
        const diskBytes = fs.readFileSync(dexFilePath);
        const jsBytes = Buffer.from(dexMod.getSetupHelperDexBytes());
        assert.strictEqual(diskBytes.subarray(0, 4).toString('ascii'), 'dex\n');
        assert.strictEqual(jsBytes.subarray(0, 4).toString('ascii'), 'dex\n');
        assert.strictEqual(jsBytes.length, diskBytes.length);
        assert.strictEqual(dexMod.SETUP_HELPER_DEX_SIZE, diskBytes.length);
        const sha = crypto.createHash('sha256').update(diskBytes).digest('hex');
        assert.strictEqual(dexMod.SETUP_HELPER_DEX_SHA256, sha);
        assert.ok(diskBytes.equals(jsBytes));
    });

    console.log(`\nAll ${passed} bypass-logic tests passed!`);
}

main().catch(err => {
    console.error('TEST FAILED:', err);
    process.exit(1);
});
