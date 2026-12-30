import { appState, restoreSessionState, saveSessionState, markSetupStateTouched } from './state.js?v=2.2.2';
import { log, showToast, updateStatusBadge, notifyDeviceDisconnected, notifyDevicePluggedIn, hideDisconnectAlert } from './ui.js?v=2.2.2';
import { ADB_ERRORS, CONFIG, loadSetupCompatConfig } from './config.js?v=2.2.2';
import { VALID_PKG_RE, isDeviceUnlockedFromDumps, isCve202548633Patched, canUseSetupStateBypass, evaluateSetupStateCompatibility } from './bypass-logic.js?v=2.2.2';

// Helper to wait
export const wait = (ms) => new Promise(resolve => setTimeout(resolve, ms));

/**
 * Execute a promise with a timeout
 */
export function withTimeout(promise, timeoutMs = CONFIG.ADB_DEFAULT_TIMEOUT_MS || 15000, errorMsg = "פסק זמן לתקשורת עם המכשיר (Timeout)") {
    let timeoutId;
    const timeoutPromise = new Promise((_, reject) => {
        timeoutId = setTimeout(() => {
            reject(new Error(errorMsg));
        }, timeoutMs);
    });

    return Promise.race([
        promise,
        timeoutPromise
    ]).finally(() => {
        if (timeoutId) clearTimeout(timeoutId);
    });
}

let daemonTimer = null;
let isDaemonRunning = false;

/**
 * Initialize WebUSB connection event listeners and heartbeat daemon
 */
export function initUsbConnectionDaemon() {
    if (typeof navigator === 'undefined' || !('usb' in navigator)) {
        return;
    }

    if (isDaemonRunning) return;
    isDaemonRunning = true;

    // 1. Native WebUSB Disconnect Event Listener
    navigator.usb.addEventListener('disconnect', (event) => {
        log(`אירוע חומרה: זוהה ניתוק התקן USB (${event.device?.productName || 'USB Device'})`, 'warn');
        handleDeviceDisconnect("כבל ה-USB נותק מהמחשב");
    });

    // 2. Native WebUSB Connect Event Listener
    navigator.usb.addEventListener('connect', (event) => {
        log(`אירוע חומרה: זוהה חיבור התקן USB (${event.device?.productName || 'USB Device'})`, 'info');
        if (notifyDevicePluggedIn) {
            notifyDevicePluggedIn(event.device?.productName || 'מכשיר אנדרואיד');
        }
    });

    // 3. Periodic Heartbeat Daemon
    startHeartbeatDaemon();
}

/**
 * Start periodic non-intrusive heartbeat to verify device liveness
 */
function startHeartbeatDaemon() {
    if (daemonTimer) clearInterval(daemonTimer);

    const interval = CONFIG.ADB_HEARTBEAT_INTERVAL_MS || 4000;
    daemonTimer = setInterval(async () => {
        if (!appState.adbConnected || appState.isExecutingCommand || !appState.adbInstance) {
            return;
        }

        try {
            // Check underlying WebUSB device status if available
            if (appState.webUsbInstance?.device && !appState.webUsbInstance.device.opened) {
                handleDeviceDisconnect("החיבור עם התקן ה-USB נסגר");
                return;
            }
        } catch (e) {
            console.warn("Heartbeat error:", e);
            handleDeviceDisconnect("החיבור למכשיר אבד");
        }
    }, interval);
}

/**
 * Handle unexpected or detected device disconnection
 */
export function handleDeviceDisconnect(reason = "המכשיר נותק מהמחשב") {
    if (!appState.adbConnected && !appState.adbInstance) return;

    appState.adbConnected = false;
    appState.adbInstance = null;
    appState.webUsbInstance = null;
    appState.lastDisconnectReason = reason;

    if (typeof window !== 'undefined' && typeof window.stopAccountPolling === 'function') {
        window.stopAccountPolling();
    }

    log(`אזהרה: ${reason}. התקשורת הופסקה.`, 'warn');

    if (appState.awaitingReboot) {
        updateStatusBadge('adb-status', '<span class="material-symbols-rounded spin-icon">sync</span> ממתין לאתחול...', '');
        return;
    }

    updateStatusBadge('adb-status', '<span class="material-symbols-rounded">link_off</span> מנותק', 'error');

    // Update ADB page buttons if visible
    const btnConnect = document.getElementById('btn-connect');
    if (btnConnect) {
        btnConnect.style.display = 'inline-flex';
        btnConnect.disabled = false;
    }
    const nextBtn = document.getElementById('btn-next-adb');
    if (nextBtn) {
        nextBtn.style.display = 'none';
        nextBtn.disabled = true;
    }

    // Call UI handler to show contextual banner / notification
    if (notifyDeviceDisconnected) {
        notifyDeviceDisconnected(reason);
    }
}

export async function connectAdb() {
    try {
        log("מאתר מכשיר אנדרואיד דרך WebUSB...", 'info');
        appState.webUsbInstance = await Adb.open("WebUSB");
        
        log("מבצע אימות מול שירות ADB במכשיר...", 'info');
        appState.adbInstance = await withTimeout(
            appState.webUsbInstance.connectAdb("host::"),
            25000,
            "המכשיר לא אישר את החיבור בזמן. ודאו שהמסך פתוח ואישרתם 'התר תמיד ממחשב זה'."
        );

        if (appState.adbInstance) {
            const usbDev = appState.webUsbInstance?.device;
            appState.deviceSerial = usbDev?.serialNumber || "";
            appState.deviceVendorId = usbDev?.vendorId ?? null;
            appState.deviceProductId = usbDev?.productId ?? null;

            await checkDeviceIntegrity();

            let model = "Generic Android";
            try {
                let shell = await withTimeout(appState.adbInstance.shell("getprop ro.product.model"), 8000);
                let rawModel = await withTimeout(readAll(shell), 8000);
                rawModel = rawModel.replace('ro.product.model:', '').trim();
                if (rawModel) model = rawModel;
            } catch (e) {
                console.warn("Could not fetch device model name:", e);
            }

            appState.deviceModel = model;
            appState.adbConnected = true;
            appState.lastDisconnectReason = null;

            updateStatusBadge('adb-status', `<span class="material-symbols-rounded">link</span> מחובר: ${model}`, 'success');

            document.getElementById('btn-connect').style.display = 'none';
            const nextBtn = document.getElementById('btn-next-adb');
            if (nextBtn) {
                nextBtn.style.display = 'inline-flex';
                nextBtn.disabled = false;
            }

            if (hideDisconnectAlert) hideDisconnectAlert();
            showToast(`מחובר בהצלחה: ${model}`);
            log(`המכשיר חובר בהצלחה (${model})`, 'success');

            const restoredLocal = restoreSessionState();
            const restoredCount = appState.disabledPackages.length || restoredLocal;
            if (restoredCount > 0) {
                const box = document.getElementById('emergency-restore-box');
                if (box) box.style.display = 'flex';
                log(`אזהרה: זוהו ${restoredCount} רכיבים שהושבתו בהפעלה קודמת. ניתן לשחזרם באמצעות כפתור השחזור.`, 'warn');
            }
        }
    } catch (e) {
        const errorMsg = parseDisconnectOrRejectionReason(e.message || String(e));
        showToast("שגיאה בחיבור: " + errorMsg);
        log(`שגיאה בחיבור למכשיר: ${errorMsg}`, 'error');
        console.error("Connect ADB error:", e);
        updateStatusBadge('adb-status', '<span class="material-symbols-rounded">link_off</span> לא מחובר', 'error');
    }
}

/**
 * Classify and format disconnection or rejection messages into clear Hebrew guidance
 */
export function parseDisconnectOrRejectionReason(rawError) {
    const err = (rawError || '').toLowerCase();

    if (err.includes('unauthorized') || err.includes('not authorized') || err.includes('rsa')) {
        return "המכשיר ממתין לאישור. הדליקו את מסך המכשיר, סמנו 'אפשר תמיד ממחשב זה' ואשרו.";
    }
    if (err.includes('offline')) {
        return "המכשיר במצב לא מקוון (Offline). נתקו וחברו מחדש את כבל ה-USB.";
    }
    if (err.includes('not found') || err.includes('no device') || err.includes('unable to claim') || err.includes('lost') || err.includes('disconnected')) {
        return "המכשיר נותק או שלא זוהה. בדקו את תקינות כבל ה-USB.";
    }
    if (err.includes('securityexception') || err.includes('permission denied')) {
        return "אין הרשאה לביצוע הפעולה (אבטחת Android חסמה את הפקודה).";
    }
    if (err.includes('timeout') || err.includes('פסק זמן')) {
        return "פסק זמן בתקשורת עם המכשיר. ודאו שהמסך אינו נעול.";
    }
    return rawError;
}

const KNOWN_SYSTEM_ADMINS = [
    'com.samsung.android.kgclient',
    'com.sec.enterprise.knox.cloudmdm.smdms',
    'com.samsung.android.knox.containercore',
    'com.sec.knox.kccagent',
    'com.google.android.apps.work.oobconfig',
    'com.google.android.gms',
    'android'
];

/**
 * Dynamically parse dumpsys device_policy output to extract Device Owner, Profile Owners, and active admins
 */
export function parseDevicePolicyDump(dumpsysOutput, targetPackage = CONFIG.TARGET_PACKAGE) {
    const result = {
        hasDeviceOwner: false,
        deviceOwnerComponent: null,
        deviceOwnerPackage: null,
        isLockSuiteDeviceOwner: false,
        isOtherMdmActive: false,
        activeMdmPackage: null,
        activeMdmComponent: null,
        activeAdmins: []
    };

    if (!dumpsysOutput || typeof dumpsysOutput !== 'string') {
        return result;
    }

    // 1. Strictly extract the "Device Owner" section.
    // The section starts with "Device Owner" (or "Device Owner (User X)") and terminates at the next top-level section:
    // e.g., "\n  Profile Owner", "\n  Enabled Device Admins", "\n  Pending System Update", etc.
    const doSectionRegex = /(?:^|\r?\n)\s*Device Owner(?:\s*\([^)]*\))?:\s*([^\r\n]*)([\s\S]*?)(?=(?:\r?\n\s{0,2}[A-Z][A-Za-z0-9_\s]+(?:\([^)]*\))?:)|$)/i;
    const match = dumpsysOutput.match(doSectionRegex);

    if (match) {
        const headerValue = (match[1] || '').trim();
        const bodyValue = match[2] || '';
        const fullSection = (headerValue + '\n' + bodyValue).trim();

        const lowerSection = fullSection.toLowerCase();
        const isExplicitNull = headerValue.toLowerCase() === 'null' || headerValue.toLowerCase() === 'none' || headerValue === '-1' || lowerSection === 'null';

        if (!isExplicitNull && fullSection.length > 0) {
            const compMatch = fullSection.match(/admin=ComponentInfo\{([^}]+)\}/i) 
                || fullSection.match(/ComponentInfo\{([^}]+)\}/i);
            const pkgMatch = fullSection.match(/package=([^\s\r\n]+)/i);

            let component = null;
            let pkg = null;

            if (compMatch && compMatch[1]) {
                component = compMatch[1].trim();
                pkg = component.includes('/') ? component.split('/')[0].trim() : component;
            } else if (pkgMatch && pkgMatch[1]) {
                pkg = pkgMatch[1].trim();
                component = pkg;
            }

            if (pkg && pkg.toLowerCase() !== 'null' && pkg.toLowerCase() !== 'none' && !KNOWN_SYSTEM_ADMINS.includes(pkg)) {
                result.hasDeviceOwner = true;
                result.deviceOwnerComponent = component;
                result.deviceOwnerPackage = pkg;
            }
        }
    }

    // 2. Classify Device Owner
    if (result.hasDeviceOwner) {
        if (result.deviceOwnerPackage === targetPackage) {
            result.isLockSuiteDeviceOwner = true;
        } else {
            result.isOtherMdmActive = true;
            result.activeMdmPackage = result.deviceOwnerPackage;
            result.activeMdmComponent = result.deviceOwnerComponent;
        }
    }

    // 3. Dynamic Active Admins extraction
    const adminMatches = dumpsysOutput.matchAll(/ComponentInfo\{([^}]+)\}/gi);
    for (const m of adminMatches) {
        if (m[1]) {
            const comp = m[1].trim();
            const pkg = comp.includes('/') ? comp.split('/')[0].trim() : comp;
            if (!result.activeAdmins.some(a => a.component === comp)) {
                result.activeAdmins.push({ component: comp, package: pkg });
            }
        }
    }

    return result;
}

/**
 * Perform a dynamic check of MDM and LockSuite package status on the connected device
 */
export async function checkDeviceMdmAndPackageStatus(targetPackage = CONFIG.TARGET_PACKAGE) {
    const status = {
        isLockSuiteInstalled: false,
        isLockSuiteDeviceOwner: false,
        isOtherMdmActive: false,
        activeMdmPackage: null,
        activeMdmComponent: null,
        hasDeviceOwner: false,
        deviceOwnerPackage: null,
        deviceOwnerComponent: null,
        activeAdmins: []
    };

    try {
        // 1. Check dumpsys device_policy
        const policyDump = await executeAdbCommand("dumpsys device_policy", "בדיקת מנהל מכשיר", true);
        const policy = parseDevicePolicyDump(policyDump, targetPackage);

        status.hasDeviceOwner = policy.hasDeviceOwner;
        status.deviceOwnerPackage = policy.deviceOwnerPackage;
        status.deviceOwnerComponent = policy.deviceOwnerComponent;
        status.isLockSuiteDeviceOwner = policy.isLockSuiteDeviceOwner;
        status.isOtherMdmActive = policy.isOtherMdmActive;
        status.activeMdmPackage = policy.activeMdmPackage;
        status.activeMdmComponent = policy.activeMdmComponent;
        status.activeAdmins = policy.activeAdmins;

        // 2. Check if LockSuite package is installed
        try {
            const pkgList = await executeAdbCommand("pm list packages", "בדיקת התקנת LockSuite", true);
            const isInstalled = pkgList.split(/\r?\n/).some(line => {
                const trimmed = line.trim();
                return trimmed === `package:${targetPackage}` || trimmed === targetPackage;
            });
            status.isLockSuiteInstalled = isInstalled;
        } catch (pkgErr) {
            console.warn("Package list check error:", pkgErr);
        }

        // Sync with appState
        appState.isLockSuiteInstalled = status.isLockSuiteInstalled;
        appState.isLockSuiteDeviceOwner = status.isLockSuiteDeviceOwner;
        appState.isOtherMdmActive = status.isOtherMdmActive;
        appState.activeMdmPackage = status.activeMdmPackage;
        appState.activeMdmComponent = status.activeMdmComponent;

    } catch (e) {
        console.warn("Device MDM & Package check failed:", e);
    }

    return status;
}

export async function checkDeviceIntegrity() {
    log("מבצע בדיקות תקינות מקדימות...", 'info');
    try {
        const sdkOut = await executeAdbCommand("getprop ro.build.version.sdk", "בדיקת גרסת אנדרואיד", true);
        const parsedSdk = parseInt(sdkOut.trim(), 10);
        
        if (!isNaN(parsedSdk) && parsedSdk > 0) {
            appState.sdkVersion = parsedSdk;
        } else {
            // Fallback check release version
            try {
                const relOut = await executeAdbCommand("getprop ro.build.version.release", "בדיקת גרסת שחרור", true);
                const relNum = parseInt(relOut.trim(), 10);
                if (relNum >= 14) appState.sdkVersion = 34;
                else if (relNum === 13) appState.sdkVersion = 33;
                else if (relNum === 12) appState.sdkVersion = 31;
                else if (relNum === 11) appState.sdkVersion = 30;
                else appState.sdkVersion = 29;
            } catch (fallbackErr) {
                appState.sdkVersion = 30; // Safe default
            }
        }

        try {
            const relOut = await executeAdbCommand("getprop ro.build.version.release", "בדיקת גרסת שחרור", true);
            appState.androidRelease = (relOut || "").trim();
        } catch (relErr) {
            appState.androidRelease = "";
        }

        try {
            const mfrOut = await executeAdbCommand("getprop ro.product.manufacturer", "בדיקת יצרן המכשיר", true);
            appState.deviceManufacturer = (mfrOut || "").trim();
        } catch (mfrErr) {
            appState.deviceManufacturer = "";
        }

        try {
            const patchOut = await executeAdbCommand("getprop ro.build.version.security_patch", "בדיקת רמת עדכון אבטחה", true);
            appState.securityPatch = (patchOut || "").trim();
        } catch (patchErr) {
            appState.securityPatch = "";
        }

        if (!appState.sdkVersion && appState.androidRelease) {
            const relNum = parseInt(appState.androidRelease, 10);
            if (relNum >= 17) appState.sdkVersion = 37;
            else if (relNum === 16) appState.sdkVersion = 36;
            else if (relNum === 15) appState.sdkVersion = 35;
            else if (relNum === 14) appState.sdkVersion = 34;
            else if (relNum === 13) appState.sdkVersion = 33;
            else if (relNum === 12) appState.sdkVersion = 31;
            else if (relNum === 11) appState.sdkVersion = 30;
            else appState.sdkVersion = 29;
        }

        appState.setupCompatConfig = await loadSetupCompatConfig();
        const setupCompat = evaluateSetupStateCompatibility({
            sdkVersion: appState.sdkVersion,
            securityPatch: appState.securityPatch,
            manufacturer: appState.deviceManufacturer,
            compatConfig: appState.setupCompatConfig
        });

        const patchLabel = appState.securityPatch ? `, אבטחה ${appState.securityPatch}` : '';
        const isPatchedCve = isCve202548633Patched(appState.sdkVersion, appState.securityPatch);
        if (appState.sdkVersion >= 36) {
            const compatNote = setupCompat.allowed
                ? 'זמין מצב עקיפה מהיר עם בדיקה יבשה (Dry-Run) ללא השבתת אפליקציות וללא אתחול (Setup-State).'
                : `מצב עקיפה מהיר מושבת זמנית לפי כלל תאימות (${setupCompat.reason}) — מומלצת הסרה ידנית עם מעקב אוטומטי או QR.`;
            log(`זוהה Android ${appState.androidRelease || '16+'} (SDK ${appState.sdkVersion}${patchLabel}). ${compatNote} שימו לב: ב-Android 16/17 יש לוודא ש-Advanced Protection Mode כבוי (עלול לחסום USB ושירות נגישות).`, 'info');
        } else if (canUseSetupStateBypass(appState.sdkVersion)) {
            const compatNote = setupCompat.allowed
                ? 'זמין מצב עקיפה מהיר עם בדיקה יבשה (Dry-Run) ללא השבתת אפליקציות וללא אתחול.'
                : `מצב עקיפה מהיר מושבת זמנית לפי כלל תאימות (${setupCompat.reason}).`;
            const backportNote = isPatchedCve
                ? ' זוהה עדכון אבטחה CVE-2025-48633 (>= 2025-12-01), לכן אתחול רענון אינו נדרש/זמין.'
                : '';
            log(`זוהה Android ${appState.androidRelease || '12–15'} (SDK ${appState.sdkVersion}${patchLabel}). ${compatNote}${backportNote}`, 'info');
        } else {
            log(`גרסת מערכת זוהתה: Android ${appState.androidRelease || ''} (SDK ${appState.sdkVersion}${patchLabel})`, 'info');
        }

        // Check if user_setup_complete was left stuck at 0 from an interrupted session
        try {
            const setupValRes = await executeAdbShellRaw(
                "settings --user 0 get secure user_setup_complete 2>/dev/null || true",
                "בדיקת user_setup_complete",
                true,
                8000
            );
            if ((setupValRes.trimmed || '') === '0') {
                markSetupStateTouched(true);
                log("אזהרה: זוהה user_setup_complete = 0 במכשיר. לחצו על 'שחזר רכיבים כעת' כדי להחזירו ל-1 מיד.", 'warn');
            }
        } catch (setupChkErr) {
            console.warn("user_setup_complete check warning:", setupChkErr);
        }

        // Check on-device authgate recovery snapshot (merges with localStorage)
        try {
            const snapRes = await executeAdbShellRaw(
                `cat ${CONFIG.ON_DEVICE_SNAPSHOT_PATH} 2>/dev/null || true`,
                "בדיקת גיבוי רכיבים",
                true,
                8000
            );
            const snapPkgs = (snapRes.output || '')
                .split(/\r?\n/)
                .map(s => s.trim())
                .filter(p => VALID_PKG_RE.test(p));
            if (snapPkgs.length > 0) {
                const merged = new Set([...(appState.disabledPackages || []), ...snapPkgs]);
                appState.disabledPackages = Array.from(merged);
                saveSessionState();
                log(`זוהו ${snapPkgs.length} רכיבים בקובץ שחזור במכשיר.`, 'warn');
            }
        } catch (snapErr) {
            console.warn("On-device snapshot check warning:", snapErr);
        }
        
        // Root check
        const cmd = "test -e /system/bin/su && echo ROOT_FOUND || test -e /system/xbin/su && echo ROOT_FOUND || test -e /sbin/su && echo ROOT_FOUND";
        const rootOut = await executeAdbCommand(cmd, "Root Check", true);
        if (rootOut.includes("ROOT_FOUND")) {
            log("אזהרה קריטית: זוהה מכשיר עם ROOT (הרשאות שורש).", 'warn');
            showToast("אזהרה: המכשיר מזוהה כבעל Root");
        }

        // Dynamic MDM & LockSuite Installation Precheck
        const mdmStatus = await checkDeviceMdmAndPackageStatus();
        if (mdmStatus.isOtherMdmActive) {
            const mdmName = mdmStatus.activeMdmPackage || "לא מזוהה";
            log(`אזהרה: זוהה מנהל מכשיר (MDM) אחר פעיל במכשיר: ${mdmName}. נדרש איפוס יצרן.`, 'warn');
            showToast(`אזהרה: קיים מנהל מכשיר (${mdmName})`);
        } else if (mdmStatus.isLockSuiteDeviceOwner) {
            log("LockSuite כבר מותקן ומוגדר כמנהל המכשיר במכשיר זה.", 'success');
        } else if (mdmStatus.isLockSuiteInstalled) {
            log("LockSuite מותקן במכשיר (טרם הוגדר כמנהל מכשיר).", 'info');
        }
    } catch (e) {
        console.warn("Device integrity check warning:", e);
    }
}

let commandQueue = Promise.resolve();

/**
 * Execute ADB command with timeout, rejection detection, and disconnect tracking.
 * All commands are sequenced to prevent WebUSB endpoint collision and packet corruption.
 */
export async function executeAdbCommand(command, description, silent = false, timeoutMs = CONFIG.ADB_DEFAULT_TIMEOUT_MS || 15000) {
    if (!appState.adbInstance) {
        throw new Error("ADB לא מחובר. יש לחבר את המכשיר מחדש.");
    }

    const execute = async () => {
        if (!appState.adbInstance) {
            throw new Error("ADB לא מחובר. יש לחבר את המכשיר מחדש.");
        }

        if (!silent) {
            log(`$ adb shell ${command}`, 'cmd');
        }

        appState.isExecutingCommand = true;

        try {
            const shellPromise = (async () => {
                let shell;
                let openAttempts = 0;
                const maxOpenAttempts = 3;

                while (openAttempts < maxOpenAttempts) {
                    openAttempts++;
                    try {
                        shell = await appState.adbInstance.shell(command);
                        break;
                    } catch (openErr) {
                        const isTransientOpenFailure = (openErr.message || '').includes('Open failed');
                        if (isTransientOpenFailure && openAttempts < maxOpenAttempts) {
                            await wait(350);
                            continue;
                        }
                        throw openErr;
                    }
                }

                return await readAll(shell);
            })();

            const response = await withTimeout(
                shellPromise,
                timeoutMs,
                `פסק זמן בביצוע הפקודה: ${description || command} (המכשיר לא השיב תוך ${timeoutMs / 1000} שניות)`
            );

            const trimmed = response.trim();
            const lowerRes = response.toLowerCase();

            if (!silent && trimmed) {
                log(trimmed, 'stdout');
            }

            // 1. Check for specific known ADB error signatures
            for (const [key, hebrewMsg] of Object.entries(ADB_ERRORS)) {
                if (response.includes(key)) {
                    // If the error signature indicates disconnect
                    if (key === "not found" || key === "device not found" || key === "closed" || key === "device offline") {
                        handleDeviceDisconnect(hebrewMsg);
                    }
                    throw new Error(`${hebrewMsg} (${key})`);
                }
            }

            // 2. Check for general failure indicators
            if (lowerRes.startsWith("error:") || lowerRes.includes("failure [") || lowerRes.includes("exception occurred while executing")) {
                throw new Error("נכשלה הפעולה: " + trimmed);
            }

            if (!silent) log(`הושלם בהצלחה: ${description}`, 'success');
            return response;

        } catch (e) {
            const rawMsg = e.message || String(e);
            const lowerMsg = rawMsg.toLowerCase();

            // Check if error is due to physical/pipe disconnection
            if (lowerMsg.includes('claim') || lowerMsg.includes('networkerror') || lowerMsg.includes('transfer') || lowerMsg.includes('lost') || lowerMsg.includes('not found') || lowerMsg.includes('closed')) {
                handleDeviceDisconnect("התקשורת עם המכשיר נותקה");
            }

            if (!silent) log(`שגיאה: ${rawMsg}`, 'error');
            throw e;
        } finally {
            appState.isExecutingCommand = false;
        }
    };

    const task = commandQueue.then(execute, execute);
    commandQueue = task.catch(() => {});
    return task;
}

/**
 * Execute ADB shell command returning raw output without throwing on Android
 * Exception / Error / Failure stdout lines. Still throws on USB disconnect / timeout.
 */
export async function executeAdbShellRaw(command, description, silent = true, timeoutMs = CONFIG.ADB_DEFAULT_TIMEOUT_MS || 15000) {
    if (!appState.adbInstance) {
        throw new Error("ADB לא מחובר. יש לחבר את המכשיר מחדש.");
    }

    const execute = async () => {
        if (!appState.adbInstance) {
            throw new Error("ADB לא מחובר. יש לחבר את המכשיר מחדש.");
        }

        if (!silent) {
            log(`$ adb shell ${command}`, 'cmd');
        }

        appState.isExecutingCommand = true;

        try {
            const shellPromise = (async () => {
                let shell;
                let openAttempts = 0;
                const maxOpenAttempts = 3;

                while (openAttempts < maxOpenAttempts) {
                    openAttempts++;
                    try {
                        shell = await appState.adbInstance.shell(command);
                        break;
                    } catch (openErr) {
                        const isTransientOpenFailure = (openErr.message || '').includes('Open failed');
                        if (isTransientOpenFailure && openAttempts < maxOpenAttempts) {
                            await wait(350);
                            continue;
                        }
                        throw openErr;
                    }
                }

                return await readAll(shell);
            })();

            const response = await withTimeout(
                shellPromise,
                timeoutMs,
                `פסק זמן בביצוע הפקודה: ${description || command} (המכשיר לא השיב תוך ${timeoutMs / 1000} שניות)`
            );

            const trimmed = (response || '').trim();
            if (!silent && trimmed) {
                log(trimmed, 'stdout');
            }
            return { output: response || '', trimmed };
        } catch (e) {
            const rawMsg = e.message || String(e);
            const lowerMsg = rawMsg.toLowerCase();
            if (
                lowerMsg.includes('claim') ||
                lowerMsg.includes('networkerror') ||
                lowerMsg.includes('transfer') ||
                lowerMsg.includes('lost') ||
                lowerMsg.includes('not found') ||
                lowerMsg.includes('closed')
            ) {
                handleDeviceDisconnect("התקשורת עם המכשיר נותקה");
            }
            if (!silent) log(`שגיאה: ${rawMsg}`, 'error');
            throw e;
        } finally {
            appState.isExecutingCommand = false;
        }
    };

    const task = commandQueue.then(execute, execute);
    commandQueue = task.catch(() => {});
    return task;
}

let pendingManualReconnectResolver = null;

/**
 * Triggered from a user click ("חבר מחדש לאחר אתחול") during post-reboot wait.
 */
export async function connectManuallyForReboot() {
    try {
        const transport = await Adb.open("WebUSB");
        if (pendingManualReconnectResolver) {
            pendingManualReconnectResolver(transport);
            return true;
        }
        // Fallback if no active wait loop is running: connect normally
        appState.webUsbInstance = transport;
        appState.adbInstance = await withTimeout(
            transport.connectAdb("host::"),
            25000,
            "המכשיר לא אישר את החיבור בזמן."
        );
        if (appState.adbInstance) {
            appState.adbConnected = true;
            appState.lastDisconnectReason = null;
            if (hideDisconnectAlert) hideDisconnectAlert();
            updateStatusBadge('adb-status', `<span class="material-symbols-rounded">link</span> מחובר: ${appState.deviceModel || 'Android'}`, 'success');
            return true;
        }
    } catch (e) {
        log(`שגיאה בחיבור ידני לאחר אתחול: ${e.message || e}`, 'warn');
        showToast("שגיאה בחיבור: " + (e.message || 'נסו שוב'));
    }
    return false;
}

/**
 * Issue reboot command to connected device (with shell fallback) and close USB handle.
 */
export async function rebootDevice() {
    const adb = appState.adbInstance;
    const usb = appState.webUsbInstance;
    let rebootSent = false;

    if (adb && typeof adb.reboot === 'function') {
        try {
            await withTimeout(adb.reboot(""), 5000, "reboot timeout");
            rebootSent = true;
        } catch (err) {
            console.warn("adb.reboot() warning (falling back to shell if still connected):", err);
        }
    }

    if (!rebootSent && appState.adbInstance) {
        try {
            await executeAdbShellRaw("svc power reboot || reboot", "אתחול מכשיר", true, 5000);
        } catch (shellErr) {
            // Expected if USB pipe drops immediately as device restarts
            console.warn("shell reboot ended (may be expected):", shellErr);
        }
    }

    try {
        if (usb && typeof usb.close === 'function') {
            usb.close();
        }
    } catch (closeErr) {
        console.warn("USB close after reboot warning:", closeErr);
    }

    appState.adbConnected = false;
    appState.adbInstance = null;
    appState.webUsbInstance = null;
}

function hasAdbUsbInterface(device) {
    if (!device || !device.configurations) return false;
    for (const conf of device.configurations) {
        for (const intf of (conf.interfaces || [])) {
            for (const alt of (intf.alternates || [])) {
                if (alt.interfaceClass === 255 && alt.interfaceSubclass === 66 && alt.interfaceProtocol === 1) {
                    return true;
                }
            }
        }
    }
    return false;
}

export async function findMatchingUsbDevice() {
    if (typeof navigator === 'undefined' || !('usb' in navigator) || typeof navigator.usb.getDevices !== 'function') {
        return null;
    }
    try {
        const devices = await navigator.usb.getDevices();
        if (!devices || devices.length === 0) return null;

        if (appState.deviceSerial) {
            const bySerial = devices.find(d => d.serialNumber && d.serialNumber === appState.deviceSerial);
            if (bySerial) return bySerial;
        }
        if (appState.deviceVendorId != null && appState.deviceProductId != null) {
            const byVidPid = devices.find(d =>
                d.vendorId === appState.deviceVendorId && d.productId === appState.deviceProductId
            );
            if (byVidPid) return byVidPid;
        }
        const byInterface = devices.find(d => hasAdbUsbInterface(d));
        return byInterface || null;
    } catch (e) {
        console.warn("getDevices error:", e);
        return null;
    }
}

/**
 * Wait for the rebooted Android device to reappear over WebUSB and reconnect ADB.
 */
export async function waitForUsbReconnectAndConnect({
    timeoutMs = CONFIG.REBOOT_RECONNECT_TIMEOUT_MS || 120000,
    onStatus = null,
    signal = null
} = {}) {
    if (typeof navigator === 'undefined' || !('usb' in navigator)) {
        return false;
    }

    const deadline = Date.now() + timeoutMs;
    let manualTransport = null;

    const onConnect = () => {
        if (onStatus) onStatus("זוהה חיבור USB מהמכשיר, מתחבר ל-ADB...");
    };
    navigator.usb.addEventListener('connect', onConnect);

    pendingManualReconnectResolver = (transport) => {
        manualTransport = transport;
    };

    try {
        while (Date.now() < deadline) {
            if (signal && signal.aborted) {
                return false;
            }

            let transport = manualTransport;
            manualTransport = null;

            if (!transport) {
                const usbDev = await findMatchingUsbDevice();
                if (usbDev) {
                    try {
                        transport = await Adb.openExisting(usbDev);
                    } catch (openErr) {
                        console.warn("Auto-open USB device retry:", openErr.message || openErr);
                        transport = null;
                    }
                }
            }

            if (transport) {
                try {
                    if (onStatus) onStatus("מאמת חיבור ADB לאחר אתחול...");
                    const adb = await withTimeout(
                        transport.connectAdb("host::"),
                        25000,
                        "פסק זמן באימות ADB לאחר אתחול"
                    );
                    if (adb) {
                        const dev = transport.device;
                        appState.webUsbInstance = transport;
                        appState.adbInstance = adb;
                        appState.adbConnected = true;
                        appState.lastDisconnectReason = null;
                        if (dev?.serialNumber) appState.deviceSerial = dev.serialNumber;
                        if (dev?.vendorId != null) appState.deviceVendorId = dev.vendorId;
                        if (dev?.productId != null) appState.deviceProductId = dev.productId;
                        updateStatusBadge('adb-status', `<span class="material-symbols-rounded">link</span> מחובר: ${appState.deviceModel || 'Android'}`, 'success');
                        if (hideDisconnectAlert) hideDisconnectAlert();
                        log("חיבור ADB חודש בהצלחה לאחר האתחול!", 'success');
                        return true;
                    }
                } catch (connErr) {
                    console.warn("ADB reconnect attempt failed, retrying:", connErr.message || connErr);
                    try { transport.close?.(); } catch (_) { }
                }
            }

            const secsLeft = Math.max(0, Math.round((deadline - Date.now()) / 1000));
            if (onStatus) onStatus(`ממתין לחיבור המכשיר מחדש... (${secsLeft} שניות נותרו)`);
            await wait(2500);
        }
        return false;
    } finally {
        pendingManualReconnectResolver = null;
        navigator.usb.removeEventListener('connect', onConnect);
    }
}

/**
 * Poll sys.boot_completed until Android finishes booting.
 */
export async function waitForBootCompleted(
    timeoutMs = CONFIG.BOOT_COMPLETE_TIMEOUT_MS || 120000,
    onStatus = null,
    signal = null
) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        if (signal && signal.aborted) return false;
        if (!appState.adbInstance) {
            await wait(2000);
            continue;
        }
        try {
            const res = await executeAdbShellRaw("getprop sys.boot_completed", "בדיקת סיום אתחול", true, 8000);
            if (res.trimmed === '1') {
                return true;
            }
        } catch (err) {
            console.warn("Boot check retry:", err.message || err);
        }
        const secsLeft = Math.max(0, Math.round((deadline - Date.now()) / 1000));
        if (onStatus) onStatus(`המכשיר עולה מחדש... (${secsLeft} שניות נותרו)`);
        await wait(2500);
    }
    return false;
}

/**
 * Poll dumpsys window + dumpsys user until user unlocks screen after reboot
 * (critical so ACTION_BOOT_COMPLETED fires and DPMS recalculates accounts).
 */
export async function waitForScreenUnlock(
    timeoutMs = CONFIG.SCREEN_UNLOCK_TIMEOUT_MS || 90000,
    onStatus = null,
    signal = null
) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        if (signal && signal.aborted) return false;
        if (!appState.adbInstance) {
            await wait(2000);
            continue;
        }
        try {
            const winRes = await executeAdbShellRaw("dumpsys window", "בדיקת נעילת מסך", true, 10000);
            const usrRes = await executeAdbShellRaw("dumpsys user", "בדיקת פתיחת משתמש", true, 10000);
            if (isDeviceUnlockedFromDumps(winRes.output, usrRes.output)) {
                return true;
            }
        } catch (err) {
            console.warn("Unlock check retry:", err.message || err);
        }
        const secsLeft = Math.max(0, Math.round((deadline - Date.now()) / 1000));
        if (onStatus) onStatus(`אנא פתחו את נעילת המסך במכשיר כדי להמשיך... (${secsLeft} שניות נותרו)`);
        await wait(2000);
    }
    return false;
}

// Stream Reader with chunk timeout support and clean teardown
export async function readAll(stream, chunkTimeoutMs = 12000) {
    if (!stream) return "";
    const decoder = new TextDecoder();
    let res = "";
    try {
        while (true) {
            let msgPromise = stream.receive();
            let msg = await withTimeout(msgPromise, chunkTimeoutMs, "פסק זמן בקריאת נתונים מהמכשיר");
            
            if (msg.cmd === "WRTE") {
                res += decoder.decode(msg.data);
                await stream.send("OKAY");
            } else if (msg.cmd === "CLSE") {
                if (stream.close) {
                    await stream.close().catch(() => {});
                }
                break;
            }
        }
    } catch (e) {
        console.warn("Stream reading interrupted or completed:", e);
        if (stream.close) {
            await stream.close().catch(() => {});
        }
    }
    return res.trim();
}
