// js/main.js
import { 
    navigateTo, 
    toggleVideo, 
    replayVideo, 
    handlePhoneFrameClick, 
    updatePhoneGuide, 
    updatePlayIcon, 
    log, 
    showToast, 
    copyLogToClipboard, 
    initStepper, 
    openConsoleModal, 
    closeConsoleModal, 
    clearConsoleLog, 
    startNewDeviceInstall,
    initTheme,
    toggleTheme,
    setTheme
} from './ui.js';
import { connectAdb, initUsbConnectionDaemon, connectManuallyForReboot } from './adb-client.js';
import { checkAccounts, runAccountBypass, restoreAccounts, getBypassPreview, removeSecondaryUser, openDeviceAccountSettings } from './accounts.js';
import { checkForUpdates, startDownload, runInstallation, setManualApkFile, resetApkBlob, cancelRebootFlow } from './installer.js?v=2.1.1';
import { appState, restoreSessionState, loadPostRebootState } from './state.js';
import { escapeHtml } from './bypass-logic.js';

// --- Rescue Banner Management ---
export function updateRescueBanner() {
    const banner = document.getElementById('emergency-restore-box') || document.getElementById('global-rescue-banner');
    const titleEl = document.getElementById('rescue-banner-title');
    const descEl = document.getElementById('rescue-banner-desc');
    const resumeBtn = document.getElementById('btn-resume-post-reboot');
    
    // Check which page is currently active
    const activePage = document.querySelector('.page.active')?.id;
    const isApplicablePage = !activePage
        || activePage === 'page-adb'
        || activePage === 'page-accounts'
        || (activePage === 'page-install' && !appState.awaitingReboot);

    const postReboot = loadPostRebootState();
    const hasPostReboot = Boolean(postReboot && postReboot.pending);
    const count = appState.disabledPackages ? appState.disabledPackages.length : 0;

    if ((count > 0 || hasPostReboot) && banner && isApplicablePage) {
        banner.style.display = 'flex';
        if (resumeBtn) resumeBtn.style.display = hasPostReboot ? 'inline-flex' : 'none';
        if (hasPostReboot && count > 0) {
            if (titleEl) titleEl.textContent = `התקנה ממתינה להמשך לאחר אתחול (${count} רכיבים מושבתים)`;
            if (descEl) descEl.textContent = `ניתן להשלים את ההתקנה כעת או לשחזר את כל הרכיבים המושבתים בלחיצת כפתור.`;
        } else if (hasPostReboot) {
            if (titleEl) titleEl.textContent = `זוהתה התקנה שנקטעה לפני אתחול`;
            if (descEl) descEl.textContent = `חברו את המכשיר ולחצו "המשך לאחר אתחול" כדי לסיים את הגדרת LockSuite.`;
        } else {
            if (titleEl) titleEl.textContent = `זוהו ${count} רכיבי מערכת מושבתים במכשיר`;
            if (descEl) descEl.textContent = `נמצאו חבילות שהושבתו זמנית (${appState.disabledPackages.join(', ')}). ניתן לשחזרן בלחיצת כפתור.`;
        }
    } else if (banner) {
        if (resumeBtn) resumeBtn.style.display = 'none';
        banner.style.display = 'none';
    }
}
window.updateRescueBanner = updateRescueBanner;

// --- Modal Handlers ---
window.openBypassModal = async () => {
    const modal = document.getElementById('modal-bypass-confirm');
    const previewBox = document.getElementById('bypass-package-preview');
    const sdk14Notice = document.getElementById('bypass-sdk14-notice');
    const rebootChk = document.getElementById('chk-allow-auto-reboot');
    const unbypassableBox = document.getElementById('bypass-unbypassable-warning');
    if (!modal) return;

    const isSdk14 = (appState.sdkVersion || 0) >= 34;
    if (sdk14Notice) sdk14Notice.style.display = isSdk14 ? 'block' : 'none';
    if (rebootChk) rebootChk.checked = appState.allowAutoReboot !== false;
    if (unbypassableBox) {
        unbypassableBox.style.display = 'none';
        unbypassableBox.innerHTML = '';
    }

    modal.classList.add('active');
    if (previewBox) {
        previewBox.innerHTML = '<div class="preview-loading"><span class="spin-icon material-symbols-rounded">sync</span> סורק רכיבים להשבתה...</div>';
    }

    if (!appState.adbConnected || !appState.adbInstance) {
        if (previewBox) {
            previewBox.innerHTML = '<div style="color: #FFB4AB;">יש לחבר את המכשיר תחילה.</div>';
        }
        return;
    }

    try {
        const preview = await getBypassPreview();
        if (unbypassableBox && preview.unbypassableAccounts && preview.unbypassableAccounts.length > 0) {
            const items = preview.unbypassableAccounts
                .map(a => `${escapeHtml(a.name)} (${escapeHtml(a.type)})`)
                .join(', ');
            unbypassableBox.style.display = 'block';
            unbypassableBox.innerHTML = `<span class="material-symbols-rounded">warning</span><div><strong>חשבונות שדורשים הסרה ידנית:</strong> ${items}.<br>חשבונות Xiaomi Mi או פרופילי עבודה אינם מושבתים אוטומטית מטעמי בטיחות.</div>`;
        }
        if (previewBox) {
            if (preview.packages.length === 0) {
                previewBox.innerHTML = '<div style="color: #A5D6A7; padding: 4px 0;">לא נמצאו רכיבים שניתן להשבית אוטומטית.</div>';
            } else {
                let html = '';
                preview.packages.forEach(pkg => {
                    html += `<div class="preview-pkg-item"><span class="material-symbols-rounded">check</span> ${escapeHtml(pkg)}</div>`;
                });
                previewBox.innerHTML = html;
            }
        }
    } catch (e) {
        console.warn("Bypass preview error:", e);
        if (previewBox) {
            previewBox.innerHTML = '<div style="color: #FFB4AB;">שירותי Google / Samsung / Microsoft וחשבונות המערכת המזוהים.</div>';
        }
    }
};

window.closeBypassModal = () => {
    const modal = document.getElementById('modal-bypass-confirm');
    if (modal) modal.classList.remove('active');
};

window.openAndroid14Modal = () => {
    const modal = document.getElementById('modal-android14-info');
    if (modal) modal.classList.add('active');
};

window.closeAndroid14Modal = () => {
    const modal = document.getElementById('modal-android14-info');
    if (modal) modal.classList.remove('active');
};

window.openConsoleModal = openConsoleModal;
window.closeConsoleModal = closeConsoleModal;
window.clearConsoleLog = clearConsoleLog;

window.handleBypassTriggerClick = (event) => {
    if (event && typeof event.stopPropagation === 'function') {
        event.stopPropagation();
    }
    // Android 16+ (SDK >= 36) patched via CVE-2025-48633; Android <= 15 uses automatic bypass
    if ((appState.sdkVersion || 0) >= 36) {
        window.openAndroid14Modal();
    } else {
        window.openBypassModal();
    }
};
// Backward compatibility alias
window.toggleBypassWarning = window.handleBypassTriggerClick;

window.executeBypassFromModal = async () => {
    const rebootChk = document.getElementById('chk-allow-auto-reboot');
    appState.allowAutoReboot = rebootChk ? Boolean(rebootChk.checked) : true;
    appState.bypassMode = true;
    appState.accountsClean = true;
    window.closeBypassModal();
    await runAccountBypass();
    updateRescueBanner();
};

window.resumePostRebootInstall = async () => {
    if (!appState.adbConnected) {
        await connectAdb();
        if (!appState.adbConnected) {
            showToast("יש לחבר את המכשיר תחילה");
            return;
        }
    }
    navigateTo('page-install', 3, { skipAutoRun: true });
    setTimeout(() => runInstallation({ resumeAfterReboot: true }), 150);
};

window.triggerManualRebootReconnect = async () => {
    await connectManuallyForReboot();
};

window.cancelRebootFlow = cancelRebootFlow;
window.openDeviceAccountSettings = openDeviceAccountSettings;

window.removeSecondaryUserPrompt = async (userId) => {
    const id = parseInt(userId, 10);
    if (isNaN(id) || id <= 0) return;
    const user = (appState.secondaryUsers || []).find(u => u.id === id);
    const label = user?.name ? `${user.name} (ID ${id})` : `משתמש ${id}`;
    const okConfirm = window.confirm(`האם להסיר את המשתמש המשני "${label}"?\nנתונים בתוך המשתמש המשני (למשל WhatsApp כפול ב-Dual Messenger) עלולים להימחק.`);
    if (!okConfirm) return;

    showToast(`מסיר משתמש ${id}...`);
    const res = await removeSecondaryUser(id);
    if (res.ok) {
        showToast(`המשתמש ${id} הוסר בהצלחה`);
        log(`המשתמש המשני ${id} הוסר בהצלחה.`, 'success');
    } else {
        showToast("שגיאה בהסרת המשתמש");
        log(`שגיאה בהסרת משתמש ${id}: ${res.output}`, 'error');
    }
    await checkAccounts();
};

window.emergencyRestoreAccounts = async () => {
    if (!appState.adbConnected) {
        showToast("יש לחבר את המכשיר תחילה");
        return;
    }
    await restoreAccounts();
    updateRescueBanner();
    showToast("כל הרכיבים שוחזרו בהצלחה");
    if (document.getElementById('page-accounts')?.classList.contains('active')) {
        await checkAccounts();
    }
};

// 1. ATTACH TO WINDOW IMMEDIATELY
window.navigateTo = (pageId, stepIndex, options) => {
    navigateTo(pageId, stepIndex, options);
    updateRescueBanner();
};
window.toggleVideo = toggleVideo;
window.replayVideo = replayVideo;
window.handlePhoneFrameClick = handlePhoneFrameClick;
window.connectAdb = async () => {
    await connectAdb();
    updateRescueBanner();
};
window.checkAccounts = checkAccounts;
window.runAccountBypass = runAccountBypass;
window.startDownload = startDownload;
window.runInstallation = runInstallation;
window.copyLogToClipboard = copyLogToClipboard;
window.startNewDeviceInstall = startNewDeviceInstall;
window.resetApkBlob = resetApkBlob;
window.toggleTheme = toggleTheme;
window.setTheme = setTheme;
window.handleManualApkSelect = (input) => {
    if (input && input.files && input.files[0]) {
        setManualApkFile(input.files[0]);
    }
};

// Immediate Theme Initialization (prevents flash of wrong theme)
initTheme();

// 2. INITIALIZE & EVENT LISTENERS
document.addEventListener('DOMContentLoaded', () => {
    initTheme();
    initStepper();
    initUsbConnectionDaemon();

    // Setup Video Listeners for immediate icon sync
    const video = document.getElementById('guide-video');
    if (video) {
        video.addEventListener('play', () => updatePlayIcon(true));
        video.addEventListener('pause', () => updatePlayIcon(false));
        video.addEventListener('ended', () => updatePlayIcon(false));
    }

    // Check Browser
    if (!('usb' in navigator)) {
        document.getElementById('page-main-content').style.display = 'none';
        document.getElementById('compatibility-notice').style.display = 'block';
    }

    // Check if previous session was interrupted with disabled packages
    const restoredCount = restoreSessionState();
    if (restoredCount > 0) {
        updateRescueBanner();
        log(`נמצאה הפעלה קודמת שנקטעה: ${restoredCount} רכיבים מושבתים במכשיר.`, 'warn');
    }

    // Close modals on ESC
    document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape') {
            window.closeBypassModal();
            window.closeAndroid14Modal();
            window.closeConsoleModal();
        }
    });
});