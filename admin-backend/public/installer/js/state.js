// js/state.js
export const appState = {
    adbConnected: false,
    accountsClean: false,
    apkDownloaded: false,
    disabledPackages: [],
    adbInstance: null,
    webUsbInstance: null,
    sdkVersion: 0, // Track Android SDK Version
    androidRelease: "", // Track Android release string (e.g. "14", "15")
    securityPatch: "", // Track ro.build.version.security_patch (e.g. "2025-12-01")
    setupStateTouched: false, // Track whether SetupHelper touched user_setup_complete
    setupCompatConfig: null, // Optional kill-switch compatibility rules loaded from setup-compat.json
    deviceManufacturer: "", // Track device manufacturer
    deviceModel: "", // Track connected device model name
    deviceSerial: "", // Track WebUSB serial for post-reboot reconnect
    deviceVendorId: null,
    deviceProductId: null,
    isExecutingCommand: false, // Prevent concurrent heartbeat while running intensive operations
    lastDisconnectReason: null,
    // Bypass & Reboot Cascade State
    bypassMode: false,
    allowAutoReboot: true,
    awaitingReboot: false,
    secondaryUsers: [],
    skippedDisablePackages: [],
    postRebootPending: false,
    // MDM & LockSuite Precheck State
    isLockSuiteInstalled: false,
    isLockSuiteDeviceOwner: false,
    isOtherMdmActive: false,
    activeMdmPackage: null,
    activeMdmComponent: null,
    // Custom .locksuite Preset Provisioning State
    loadedPreset: null, // { json, obj, summary }
    presetFromHandoff: false,
    lastPresetResult: null // { ok, presetName, pinStatus, raw }
};

const SETUP_STATE_TOUCHED_KEY = 'mdm_setup_state_touched';

export function markSetupStateTouched(touched) {
    appState.setupStateTouched = Boolean(touched);
    try {
        if (appState.setupStateTouched) {
            localStorage.setItem(SETUP_STATE_TOUCHED_KEY, '1');
        } else {
            localStorage.removeItem(SETUP_STATE_TOUCHED_KEY);
        }
    } catch (e) {
        console.error("Failed to persist setup state flag", e);
    }
}

export function saveSessionState() {
    try {
        if (appState.disabledPackages.length > 0) {
            localStorage.setItem('mdm_disabled_packages', JSON.stringify(appState.disabledPackages));
        } else {
            localStorage.removeItem('mdm_disabled_packages');
        }
    } catch (e) {
        console.error("Failed to save session state", e);
    }
}

export function restoreSessionState() {
    try {
        if (localStorage.getItem(SETUP_STATE_TOUCHED_KEY) === '1') {
            appState.setupStateTouched = true;
        }
        const saved = localStorage.getItem('mdm_disabled_packages');
        if (saved) {
            const parsed = JSON.parse(saved);
            if (Array.isArray(parsed) && parsed.length > 0) {
                appState.disabledPackages = parsed;
                return parsed.length; // Return count of disabled packages
            }
        }
    } catch (e) {
        console.error("Failed to restore session state", e);
    }
    return 0;
}

const POST_REBOOT_STATE_KEY = 'mdm_post_reboot_state';
const POST_REBOOT_TTL_MS = 30 * 60 * 1000;

export function savePostRebootState(meta = {}) {
    appState.postRebootPending = true;
    try {
        const payload = {
            pending: true,
            isApkInstalled: Boolean(meta.isApkInstalled),
            sdkVersion: appState.sdkVersion || 0,
            deviceModel: appState.deviceModel || '',
            deviceSerial: appState.deviceSerial || '',
            timestamp: Date.now()
        };
        localStorage.setItem(POST_REBOOT_STATE_KEY, JSON.stringify(payload));
    } catch (e) {
        console.error("Failed to save post-reboot state", e);
    }
}

export function loadPostRebootState() {
    try {
        const raw = localStorage.getItem(POST_REBOOT_STATE_KEY);
        if (!raw) return null;
        const parsed = JSON.parse(raw);
        if (!parsed || !parsed.pending) return null;
        if (parsed.timestamp && (Date.now() - parsed.timestamp) > POST_REBOOT_TTL_MS) {
            clearPostRebootState();
            return null;
        }
        return parsed;
    } catch (e) {
        console.error("Failed to load post-reboot state", e);
        return null;
    }
}

export function clearPostRebootState() {
    appState.postRebootPending = false;
    try {
        localStorage.removeItem(POST_REBOOT_STATE_KEY);
    } catch (e) {
        console.error("Failed to clear post-reboot state", e);
    }
}

export function clearSessionState() {
    appState.disabledPackages = [];
    appState.bypassMode = false;
    appState.awaitingReboot = false;
    appState.skippedDisablePackages = [];
    appState.secondaryUsers = [];
    appState.securityPatch = "";
    appState.setupStateTouched = false;
    appState.isLockSuiteInstalled = false;
    appState.isLockSuiteDeviceOwner = false;
    appState.isOtherMdmActive = false;
    appState.activeMdmPackage = null;
    appState.activeMdmComponent = null;
    clearPostRebootState();
    try {
        localStorage.removeItem('mdm_disabled_packages');
        localStorage.removeItem(SETUP_STATE_TOUCHED_KEY);
    } catch (e) {
        console.error("Failed to clear session state", e);
    }
}