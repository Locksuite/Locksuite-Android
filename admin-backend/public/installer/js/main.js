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
} from './ui.js?v=2.2.2';
import { connectAdb, executeAdbShellRaw, initUsbConnectionDaemon, connectManuallyForReboot } from './adb-client.js?v=2.2.2';
import {
    checkAccounts,
    runAccountBypass,
    restoreAccounts,
    getBypassPreview,
    removeSecondaryUser,
    openDeviceAccountSettings,
    startAccountPolling,
    stopAccountPolling,
    toggleAccountPolling
} from './accounts.js?v=2.2.2';
import { checkForUpdates, startDownload, runInstallation, setManualApkFile, resetApkBlob, cancelRebootFlow } from './installer.js?v=2.2.2';
import { appState, restoreSessionState, loadPostRebootState, markSetupStateTouched } from './state.js?v=2.2.2';
import { CONFIG } from './config.js?v=2.2.2';
import { escapeHtml, isCve202548633Patched, evaluateSetupStateCompatibility } from './bypass-logic.js?v=2.2.2';
import { getSetupHelperDexBytes } from './setup-helper-dex.js?v=2.2.2';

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
    const setupTouched = Boolean(appState.setupStateTouched);

    if ((count > 0 || hasPostReboot || setupTouched) && banner && isApplicablePage) {
        banner.style.display = 'flex';
        if (resumeBtn) resumeBtn.style.display = hasPostReboot ? 'inline-flex' : 'none';
        if (hasPostReboot && count > 0) {
            if (titleEl) titleEl.textContent = `התקנה ממתינה להמשך לאחר אתחול (${count} רכיבים מושבתים)`;
            if (descEl) descEl.textContent = `ניתן להשלים את ההתקנה כעת או לשחזר את כל הרכיבים המושבתים בלחיצת כפתור.`;
        } else if (hasPostReboot) {
            if (titleEl) titleEl.textContent = `זוהתה התקנה שנקטעה לפני אתחול`;
            if (descEl) descEl.textContent = `חברו את המכשיר ולחצו "המשך לאחר אתחול" כדי לסיים את הגדרת LockSuite.`;
        } else if (setupTouched && count > 0) {
            if (titleEl) titleEl.textContent = `נדרש שחזור רכיבים והגדרה ראשונית (${count} רכיבים)`;
            if (descEl) descEl.textContent = `ייתכן ש-user_setup_complete נשאר ב-0 ושירותים הושבתו. לחצו "שחזר רכיבים כעת" לתיקון מיידי בלחיצה אחת.`;
        } else if (setupTouched) {
            if (titleEl) titleEl.textContent = `זוהה מצב הגדרה ראשונית פתוח (user_setup_complete = 0)`;
            if (descEl) descEl.textContent = `אם כפתור הבית או ההתראות לא מגיבים, לחצו "שחזר רכיבים כעת" כדי להחזיר את user_setup_complete ל-1 מיד.`;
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
    const previewTitle = document.getElementById('bypass-preview-title');
    const setupStateNotice = document.getElementById('bypass-setup-state-notice');
    const sdk14Notice = document.getElementById('bypass-sdk14-notice');
    const rebootChk = document.getElementById('chk-allow-auto-reboot');
    const unbypassableBox = document.getElementById('bypass-unbypassable-warning');
    if (!modal) return;

    const sdk = appState.sdkVersion || 0;
    const canSetup = evaluateSetupStateCompatibility({
        sdkVersion: sdk,
        securityPatch: appState.securityPatch,
        manufacturer: appState.deviceManufacturer,
        compatConfig: appState.setupCompatConfig
    }).allowed;
    const isCvePatched = isCve202548633Patched(sdk, appState.securityPatch);
    const showFallbackRebootNotice = sdk >= 34 && !isCvePatched;

    if (setupStateNotice) setupStateNotice.style.display = canSetup ? 'block' : 'none';
    if (sdk14Notice) sdk14Notice.style.display = showFallbackRebootNotice ? 'block' : 'none';
    if (rebootChk) rebootChk.checked = appState.allowAutoReboot !== false;
    if (unbypassableBox) {
        unbypassableBox.style.display = 'none';
        unbypassableBox.innerHTML = '';
    }

    if (previewTitle) {
        if (canSetup && isCvePatched) {
            previewTitle.textContent = 'סטטוס השבתת אפליקציות:';
        } else if (canSetup) {
            previewTitle.textContent = 'רכיבי גיבוי (יושבתו רק אם המצב המהיר ייחסם):';
        } else {
            previewTitle.textContent = 'רכיבים שיושבתו זמנית לצורך ההתקנה:';
        }
    }

    modal.classList.add('active');
    if (previewBox) {
        previewBox.innerHTML = canSetup && isCvePatched
            ? '<div style="color: #A5D6A7; padding: 4px 0;">אף אפליקציה לא תושבת — המערכת תשתמש בהפעלה מהירה אטומית (Setup-State) ללא אתחול.</div>'
            : '<div class="preview-loading"><span class="spin-icon material-symbols-rounded">sync</span> סורק רכיבים להשבתה...</div>';
    }

    if (!appState.adbConnected || !appState.adbInstance) {
        if (previewBox) {
            previewBox.innerHTML = '<div style="color: #FFB4AB;">יש לחבר את המכשיר תחילה.</div>';
        }
        return;
    }

    try {
        const preview = await getBypassPreview();
        const warnings = [];
        if (canSetup && (preview.isXiaomiDevice || preview.hasXiaomiAccount)) {
            warnings.push(`<strong>שימו לב למכשיר Xiaomi / HyperOS:</strong> ודאו שהאפשרות <strong>"ניפוי באגים ב-USB (הגדרות אבטחה)"</strong> מופעלת באפשרויות מפתחים כדי שהמצב המהיר יצליח.`);
        }
        if (!canSetup && preview.unbypassableAccounts && preview.unbypassableAccounts.length > 0) {
            const items = preview.unbypassableAccounts
                .map(a => `${escapeHtml(a.name)} (${escapeHtml(a.type)})`)
                .join(', ');
            warnings.push(`<strong>חשבונות שדורשים הסרה ידנית:</strong> ${items}.<br>חשבונות Xiaomi Mi או פרופילי עבודה אינם מושבתים אוטומטית מטעמי בטיחות.`);
        }
        if (unbypassableBox && warnings.length > 0) {
            unbypassableBox.style.display = 'block';
            unbypassableBox.innerHTML = `<span class="material-symbols-rounded">warning</span><div>${warnings.join('<br><br>')}</div>`;
        }
        if (previewBox && !(canSetup && isCvePatched)) {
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
        if (previewBox && !(canSetup && isCvePatched)) {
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
    window.openBypassModal();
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
window.startAccountPolling = startAccountPolling;
window.stopAccountPolling = stopAccountPolling;
window.toggleAccountPolling = toggleAccountPolling;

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
    try {
        const dexPath = CONFIG.SETUP_HELPER_DEVICE_PATH || '/data/local/tmp/.locksuite_setup_helper.dex';
        const cur = await executeAdbShellRaw("settings --user 0 get secure user_setup_complete 2>/dev/null || true", "בדיקת user_setup_complete", true, 8000);
        if ((cur.trimmed || '') === '0' || appState.setupStateTouched) {
            if ((appState.sdkVersion || 0) >= 31 && appState.adbInstance) {
                try {
                    const chkDex = await executeAdbShellRaw(`test -f '${dexPath}' && echo OK || echo MISS`, "בדיקת קובץ עזר", true, 6000);
                    if (!chkDex.output.includes('OK')) {
                        const dexBytes = getSetupHelperDexBytes();
                        const file = new File([dexBytes], 'setup-helper.dex', { type: 'application/octet-stream' });
                        const sync = await appState.adbInstance.sync();
                        try {
                            await sync.push(file, dexPath, 0o644);
                        } finally {
                            await sync.quit();
                        }
                    }
                } catch (pushErr) {
                    console.warn("Emergency SetupHelper push warning:", pushErr);
                }
            }
            await executeAdbShellRaw(
                `chmod 0444 '${dexPath}' 2>/dev/null || true; settings --user 0 put secure user_setup_complete 1; if [ -f '${dexPath}' ]; then CLASSPATH='${dexPath}' app_process /system/bin com.locksuite.SetupHelper 0; fi; rm -f '${dexPath}' 2>/dev/null || true`,
                "שחזור user_setup_complete",
                true,
                15000
            );
            markSetupStateTouched(false);
            log("שוחזר מצב הגדרה ראשונית (user_setup_complete = 1).", 'success');
        } else {
            await executeAdbShellRaw(`rm -f '${dexPath}' 2>/dev/null || true`, "ניקוי קובץ עזר", true, 6000);
            markSetupStateTouched(false);
        }
    } catch (e) {
        console.warn("SetupHelper emergency cleanup warning:", e);
    }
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

    // Check if previous session was interrupted with disabled packages or setup-state
    const restoredCount = restoreSessionState();
    if (restoredCount > 0 || appState.setupStateTouched) {
        updateRescueBanner();
        if (restoredCount > 0) {
            log(`נמצאה הפעלה קודמת שנקטעה: ${restoredCount} רכיבים מושבתים במכשיר.`, 'warn');
        }
        if (appState.setupStateTouched) {
            log("נמצאה הפעלה קודמת שנגעה ב-user_setup_complete. חברו את המכשיר ולחצו 'שחזר רכיבים כעת' לווידוא/תיקון.", 'warn');
        }
    }

    // Close modals on ESC
    document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape') {
            window.closeBypassModal();
            window.closeAndroid14Modal();
            window.closeConsoleModal();
        }
    });

    // Optional .locksuite preset picker & Preset Studio handoff
    initPresetControls();
});

function renderPresetCard() {
    const handoffBanner = document.getElementById('ls-preset-handoff-banner');
    const summaryBox = document.getElementById('ls-preset-summary');
    const sumName = document.getElementById('ls-preset-sum-name');
    const sumPills = document.getElementById('ls-preset-sum-pills');
    const dropzone = document.getElementById('ls-preset-dropzone');
    const errEl = document.getElementById('ls-preset-error');
    const p = appState.loadedPreset;
    if (errEl) { errEl.style.display = 'none'; errEl.textContent = ''; }
    if (!p || !p.summary) {
        if (handoffBanner) handoffBanner.style.display = 'none';
        if (summaryBox) summaryBox.style.display = 'none';
        if (dropzone) dropzone.style.display = 'flex';
        return;
    }
    const s = p.summary;
    if (handoffBanner) handoffBanner.style.display = appState.presetFromHandoff ? 'block' : 'none';
    if (dropzone) dropzone.style.display = 'none';
    if (summaryBox) summaryBox.style.display = 'block';
    if (sumName) sumName.textContent = s.presetName;
    if (sumPills) {
        const pills = [
            `<span class="ls-preset-pill">${escapeHtml(s.masterProfileId)}</span>`,
            `<span class="ls-preset-pill">Store: ${escapeHtml(s.storeMode)}</span>`
        ];
        if (s.extrasCount > 0) pills.push(`<span class="ls-preset-pill">+${s.extrasCount} apps</span>`);
        if (s.dnsCount > 0) pills.push(`<span class="ls-preset-pill">${s.dnsCount} DNS</span>`);
        if (s.hasPin) pills.push(`<span class="ls-preset-pill gold">PIN ✓</span>`);
        if (s.stealthMode) pills.push(`<span class="ls-preset-pill gold">Stealth</span>`);
        sumPills.innerHTML = pills.join('');
    }
}

function loadPresetJsonString(jsonStr, fromHandoff = false) {
    const codec = window.LockSuitePresetCodec;
    const errEl = document.getElementById('ls-preset-error');
    if (!codec) return false;
    try {
        const obj = JSON.parse(String(jsonStr || ''));
        const check = codec.verifyPresetObject(obj);
        if (!check.valid) {
            if (errEl) {
                errEl.textContent = `קובץ פרופיל לא תקין (${check.reason}).`;
                errEl.style.display = 'block';
            }
            return false;
        }
        appState.loadedPreset = { json: String(jsonStr), obj, summary: check.summary };
        appState.presetFromHandoff = Boolean(fromHandoff);
        renderPresetCard();
        log(`נטען פרופיל מותאם: ${check.summary.presetName}`, 'info');
        return true;
    } catch (e) {
        if (errEl) {
            errEl.textContent = `שגיאה בקריאת הקובץ: ${e.message}`;
            errEl.style.display = 'block';
        }
        return false;
    }
}

function initPresetControls() {
    const fileInput = document.getElementById('ls-preset-file-input');
    const dropzone = document.getElementById('ls-preset-dropzone');
    const clearBtn = document.getElementById('ls-preset-clear-btn');
    if (fileInput) {
        fileInput.addEventListener('change', (ev) => {
            const file = ev.target && ev.target.files && ev.target.files[0];
            if (!file) return;
            const reader = new FileReader();
            reader.onload = () => loadPresetJsonString(reader.result, false);
            reader.readAsText(file);
        });
    }
    if (dropzone) {
        dropzone.addEventListener('dragover', (e) => { e.preventDefault(); dropzone.classList.add('dragover'); });
        dropzone.addEventListener('dragleave', () => dropzone.classList.remove('dragover'));
        dropzone.addEventListener('drop', (e) => {
            e.preventDefault();
            dropzone.classList.remove('dragover');
            const file = e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0];
            if (!file) return;
            const reader = new FileReader();
            reader.onload = () => loadPresetJsonString(reader.result, false);
            reader.readAsText(file);
        });
    }
    if (clearBtn) {
        clearBtn.addEventListener('click', () => {
            appState.loadedPreset = null;
            appState.presetFromHandoff = false;
            if (window.LockSuitePresetCodec) window.LockSuitePresetCodec.clearHandoffPreset();
            if (fileInput) fileInput.value = '';
            renderPresetCard();
        });
    }
    if (window.LockSuitePresetCodec) {
        const handoff = window.LockSuitePresetCodec.loadHandoffPreset();
        if (handoff && handoff.json) {
            appState.loadedPreset = handoff;
            appState.presetFromHandoff = true;
            renderPresetCard();
        }
    }
}