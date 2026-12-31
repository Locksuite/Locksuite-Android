// js/installer.js
import { appState, savePostRebootState, clearPostRebootState, markSetupStateTouched } from './state.js?v=2.2.2';
import { CONFIG, loadSetupCompatConfig } from './config.js?v=2.2.2';
import {
    executeAdbCommand,
    executeAdbShellRaw,
    wait,
    checkDeviceMdmAndPackageStatus,
    rebootDevice,
    waitForUsbReconnectAndConnect,
    waitForBootCompleted,
    waitForScreenUnlock
} from './adb-client.js?v=2.2.2';
import { log, showToast, updateProgress, navigateTo, resetMilestones, updateMilestone, setInstallHeroState, clearConsoleLog, setPhonePanelState } from './ui.js?v=2.2.2';
import { restoreAccounts, disableAuthenticatorsForInstall, getSecondaryUsers } from './accounts.js?v=2.2.2';
import {
    escapeHtml,
    classifyDpmError,
    isCve202548633Patched,
    canUseSetupStateBypass,
    evaluateSetupStateCompatibility,
    shouldAttemptLevel3Reboot,
    buildAtomicSetupBypassCommand,
    parseAtomicSetupBypassOutput,
    mergeAccessibilityServices
} from './bypass-logic.js?v=2.2.2';
import { getSetupHelperDexBytes } from './setup-helper-dex.js?v=2.2.2';

let activeRebootAbort = null;
let isInstalling = false;

let apkBlob = null;
let foundRelease = null;

/**
 * Format bytes into human readable format (MB/KB)
 */
function formatBytes(bytes) {
    if (!bytes || isNaN(bytes)) return '0 B';
    const mb = bytes / (1024 * 1024);
    if (mb >= 1) return `${mb.toFixed(1)} MB`;
    const kb = bytes / 1024;
    return `${kb.toFixed(0)} KB`;
}

/**
 * Fetch with configurable timeout (prevents hanging on ISP filter inspection)
 */
async function fetchWithTimeout(url, options = {}, timeoutMs = CONFIG.APK_FETCH_TIMEOUT_MS || 8000) {
    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), timeoutMs);
    try {
        const resp = await fetch(url, { ...options, signal: controller.signal });
        return resp;
    } catch (err) {
        if (err.name === 'AbortError') {
            throw new Error(`פסק זמן בשרת (Timeout לאחר ${timeoutMs / 1000} שניות)`);
        }
        throw err;
    } finally {
        clearTimeout(timeoutId);
    }
}

/**
 * Download a stream with progress reporting and stream fault protection
 */
async function downloadStreamWithProgress(resp, onProgress) {
    if (!resp.body || !resp.body.getReader) {
        const blob = await resp.blob();
        if (onProgress) onProgress(blob.size, blob.size);
        return blob;
    }

    const reader = resp.body.getReader();
    const lenHeader = resp.headers.get('Content-Length');
    const totalBytes = lenHeader ? parseInt(lenHeader, 10) : 0;
    let receivedBytes = 0;
    const chunks = [];

    try {
        while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            chunks.push(value);
            receivedBytes += value.length;
            if (onProgress) {
                onProgress(receivedBytes, totalBytes);
            }
        }
    } catch (streamErr) {
        throw new Error(`שגיאת הזרמת נתונים (Stream Error): ${streamErr.message}`);
    }

    return new Blob(chunks, { type: 'application/vnd.android.package-archive' });
}

/**
 * Resolve local APK path relative to current document base
 */
function getLocalApkUrl() {
    let base = window.location.href.split('?')[0].split('#')[0];
    if (!base.endsWith('/')) {
        base = base.substring(0, base.lastIndexOf('/') + 1);
    }
    return new URL(CONFIG.APK_LOCAL_PATH, base).href;
}

/**
 * Multi-tier resilient APK fetching with vast CDN fallback layer
 */
export async function fetchApkBlobWithFallbacks(onProgress) {
    if (apkBlob) return apkBlob;

    const sources = [];

    // 1. Primary: Local relative path
    const localUrl = getLocalApkUrl();
    sources.push({ name: "קובץ מקומי (Local Repo)", url: `${localUrl}?t=${Date.now()}` });

    // 2. Secondary: Configured Fallback URLs (GitHack, jsDelivr, Staticaly, GitHub raw, Releases)
    if (Array.isArray(CONFIG.APK_FALLBACK_URLS)) {
        CONFIG.APK_FALLBACK_URLS.forEach((u, i) => {
            let label = "גיבוי ענן";
            if (u.includes('rawcdn.githack.com')) label = "GitHack CDN (Cloudflare)";
            else if (u.includes('raw.githack.com')) label = "GitHack Dev CDN";
            else if (u.includes('fastly.jsdelivr.net')) label = "jsDelivr Fastly Edge";
            else if (u.includes('gcore.jsdelivr.net')) label = "jsDelivr GCore Edge";
            else if (u.includes('testingcf.jsdelivr.net')) label = "jsDelivr Cloudflare Edge";
            else if (u.includes('cdn.jsdelivr.net')) label = "jsDelivr Main CDN";
            else if (u.includes('staticaly.com')) label = "Staticaly CDN";
            else if (u.includes('raw.githubusercontent')) label = "GitHub Raw Mirror";
            else if (u.includes('releases')) label = "שרת גיבוי ישיר (GitHub Releases)";
            sources.push({ name: `${label} (${i + 1})`, url: `${u}?t=${Date.now()}` });
        });
    }

    // Try sources sequentially
    for (const source of sources) {
        try {
            log(`טוען מ-${source.name}...`, 'info');
            const resp = await fetchWithTimeout(source.url);
            if (!resp.ok) {
                log(`טעינה מ-${source.name} נכשלה (קוד: ${resp.status})`, 'warn');
                continue;
            }

            // Verify content type is not HTML (which occurs on filter block pages or 404 pages)
            const ctype = (resp.headers.get('Content-Type') || '').toLowerCase();
            if (ctype.includes('text/html')) {
                log(`התקבלה תשובת HTML/חסימת תוכן מ-${source.name}`, 'warn');
                continue;
            }

            const blob = await downloadStreamWithProgress(resp, (received, total) => {
                if (onProgress) onProgress(received, total, source.name);
            });

            // Sanity check: valid APK should be at least 1MB
            if (blob && blob.size > 1000000) {
                apkBlob = blob;
                appState.apkDownloaded = true;
                log(`הקובץ נטען בהצלחה מ-${source.name} (${formatBytes(blob.size)})`, 'success');
                return apkBlob;
            } else {
                log(`הקובץ שהתקבל קטן מדי (${formatBytes(blob?.size || 0)})`, 'warn');
            }
        } catch (err) {
            log(`שגיאה בגישה ל-${source.name}: ${err.message}`, 'warn');
        }
    }

    // 3. Last Resort: Live lookup against GitHub Releases API
    const ghUsers = [CONFIG.INSTALLER_REPO_OWNER, CONFIG.GITHUB_USERNAME, CONFIG.FALLBACK_GITHUB_USERNAME].filter(Boolean);
    for (const user of ghUsers) {
        try {
            const repoName = user === CONFIG.INSTALLER_REPO_OWNER ? CONFIG.INSTALLER_REPO_NAME : CONFIG.GITHUB_REPO_NAME;
            log(`מחפש גרסה עדכנית ב-GitHub Releases (${user}/${repoName})...`, 'info');
            const apiResp = await fetchWithTimeout(`https://api.github.com/repos/${user}/${repoName}/releases/latest`);
            if (!apiResp.ok) continue;

            const data = await apiResp.json();
            const asset = data.assets && data.assets.find(a => a.name.endsWith('.apk'));
            if (asset) {
                const dlUrl = asset.browser_download_url || asset.url;
                log(`מוריד גרסה רשמית ${data.tag_name}...`, 'info');
                const resp = await fetchWithTimeout(dlUrl);
                if (resp.ok) {
                    const blob = await downloadStreamWithProgress(resp, (received, total) => {
                        if (onProgress) onProgress(received, total, `GitHub Release ${data.tag_name}`);
                    });
                    if (blob && blob.size > 1000000) {
                        apkBlob = blob;
                        appState.apkDownloaded = true;
                        log(`הורד בהצלחה מ-GitHub (${formatBytes(blob.size)})`, 'success');
                        return apkBlob;
                    }
                }
            }
        } catch (ghErr) {
            log(`פנייה ל-GitHub API (${user}) נכשלה: ${ghErr.message}`, 'warn');
        }
    }

    throw new Error("לא ניתן היה להוריד את קובץ ה-APK מאף מקור (חסימת רשת/נטפרי). באפשרותך לבחור את הקובץ ידנית למטה.");
}

/**
 * Handle manual APK file selection from local filesystem
 */
export function setManualApkFile(file) {
    if (!file) return;
    if (!file.name.toLowerCase().endsWith('.apk')) {
        showToast("יש לבחור קובץ APK בלבד");
        return;
    }

    apkBlob = file;
    appState.apkDownloaded = true;
    log(`נטען קובץ מקומי שנבחר: ${file.name} (${formatBytes(file.size)})`, 'success');
    showToast(`נטען: ${file.name}`);

    const fallbackBox = document.getElementById('manual-apk-box');
    if (fallbackBox) fallbackBox.style.display = 'none';

    // Enable install button if on install page
    const btn = document.getElementById('btn-install-start');
    if (btn) btn.disabled = false;
}

export async function checkForUpdates() {
    const infoText = document.getElementById('update-info-text');
    const btn = document.getElementById('btn-download');

    try {
        const ghUser = CONFIG.GITHUB_USERNAME || CONFIG.FALLBACK_GITHUB_USERNAME;
        const resp = await fetch(`https://api.github.com/repos/${ghUser}/${CONFIG.GITHUB_REPO_NAME}/releases/latest`);
        if (!resp.ok) throw new Error("GitHub Error");
        const data = await resp.json();
        const asset = data.assets && data.assets.find(a => a.name.endsWith('.apk'));

        if (asset) {
            foundRelease = asset;
            infoText.innerHTML = `גרסה חדשה: <b>${data.tag_name}</b>`;
            btn.disabled = false;
        } else { throw new Error("No APK"); }
    } catch (e) {
        infoText.innerText = "משתמש בגרסה מובנית.";
        console.error(e);
    }
}

export async function startDownload() {
    if (!foundRelease) return;
    const btn = document.getElementById('btn-download');
    const bar = document.getElementById('dl-progress-bar');
    const statusText = document.getElementById('dl-status-text');

    btn.disabled = true;
    document.getElementById('dl-progress-wrapper').style.display = 'block';

    try {
        const downloadUrl = foundRelease.browser_download_url || foundRelease.url;
        const resp = await fetch(downloadUrl);
        if (!resp.ok) throw new Error("Download failed");

        apkBlob = await downloadStreamWithProgress(resp, (received, total) => {
            if (total > 0) {
                const percent = Math.round((received / total) * 100);
                if (bar) bar.style.width = percent + "%";
                if (statusText) statusText.innerText = `מוריד... ${formatBytes(received)} / ${formatBytes(total)} (${percent}%)`;
            } else {
                if (statusText) statusText.innerText = `מוריד... ${formatBytes(received)}`;
            }
        });

        appState.apkDownloaded = true;
        if (statusText) statusText.innerText = "ההורדה הושלמה!";
        setTimeout(() => navigateTo('page-install', 4), 800);
    } catch (e) {
        showToast("שגיאה בהורדה");
        console.error(e);
        btn.disabled = false;
        if (statusText) statusText.innerText = "שגיאה בהורדה, מנסה מקור חלופי בהמשך.";
    }
}

/**
 * Clean up incomplete installation artifacts and restore state
 */
async function rollbackInstallation(isApkInstalled = false) {
    log("מבצע שחזור וביטול שינויים (Rollback)...", 'warn');

    // 1. Uninstall partially installed APK if owner couldn't be granted
    if (isApkInstalled) {
        try {
            log(`מסיר את חבילת הניהול (${CONFIG.TARGET_PACKAGE}) כדי למנוע השארת אפליקציה שבורה...`, 'info');
            await executeAdbCommand(`pm uninstall ${CONFIG.TARGET_PACKAGE}`, "Uninstall incomplete MDM", true);
        } catch (e) {
            console.warn("Uninstall during rollback skipped/failed", e);
        }
    }

    // 2. Remove pushed temp APK file
    try {
        await executeAdbCommand("rm -f /data/local/tmp/app.apk", "Cleanup Temp APK", true);
    } catch (e) {
        console.warn("Temp cleanup skipped/failed", e);
    }

    // 3. Restore all disabled packages
    if (appState.disabledPackages.length > 0) {
        await restoreAccounts();
    }
}

export function resetApkBlob() {
    apkBlob = null;
    foundRelease = null;
}

function showRebootWaitUI(phase, title, desc, showReconnectBtn = false) {
    const card = document.getElementById('reboot-wait-card');
    const titleEl = document.getElementById('reboot-wait-title');
    const descEl = document.getElementById('reboot-wait-desc');
    const reconnectBtn = document.getElementById('btn-manual-reconnect-reboot');

    if (card) card.style.display = 'block';
    if (titleEl && title) titleEl.textContent = title;
    if (descEl && desc) descEl.textContent = desc;
    if (reconnectBtn) reconnectBtn.style.display = showReconnectBtn ? 'inline-flex' : 'none';

    for (let i = 1; i <= 3; i++) {
        const pill = document.getElementById(`reboot-step-${i}`);
        if (!pill) continue;
        pill.classList.remove('active', 'done');
        if (i < phase) pill.classList.add('done');
        else if (i === phase) pill.classList.add('active');
    }
}

function hideRebootWaitUI() {
    const card = document.getElementById('reboot-wait-card');
    if (card) card.style.display = 'none';
}

export async function cancelRebootFlow() {
    if (activeRebootAbort) {
        activeRebootAbort.abort();
        activeRebootAbort = null;
    }
    appState.awaitingReboot = false;
    appState.bypassMode = false;
    clearPostRebootState();
    hideRebootWaitUI();
    showToast("תהליך האתחול בוטל");
    log("תהליך האתחול בוטל על ידי המשתמש.", 'warn');

    if (appState.adbConnected && appState.disabledPackages.length > 0) {
        await restoreAccounts();
    }
    if (typeof window !== 'undefined' && window.updateRescueBanner) {
        window.updateRescueBanner();
    }
}

/**
 * Display structured failure information and recovery actions in the UI
 */
function showInstallationFailureUI(errorMessage) {
    const errorBox = document.getElementById('install-error-box');
    const errorTitle = document.getElementById('install-error-title');
    const errorDesc = document.getElementById('install-error-desc');
    const btnBackAcc = document.getElementById('btn-err-back-accounts');

    if (!errorBox) return;

    errorBox.style.display = 'block';

    const lowerMsg = (errorMessage || '').toLowerCase();

    if (lowerMsg.includes('הגדרות אבטחה') || lowerMsg.includes('security settings')) {
        if (errorTitle) errorTitle.innerText = "נדרשת הרשאת 'הגדרות אבטחה' ב-Xiaomi";
        if (errorDesc) {
            errorDesc.innerHTML = `${escapeHtml(errorMessage)}<br><strong>פתחו הגדרות → אפשרויות מפתחים והפעילו "ניפוי באגים ב-USB (הגדרות אבטחה)", ולאחר מכן לחצו "נסה שוב".</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'inline-flex';
    } else if (lowerMsg.includes('המצב המהיר נחסם') || lowerMsg.includes('cve-2025-48633') || lowerMsg.includes("can't set package") || lowerMsg.includes('setup-state')) {
        if (errorTitle) errorTitle.innerText = "הגדרת Device Owner נחסמה במכשיר";
        if (errorDesc) {
            errorDesc.innerHTML = `${escapeHtml(errorMessage)}<br><strong>פתחו את "יומן פקודות" → "העתק לוג" כדי לבדוק את פירוט השגיאה המדויק מהמכשיר.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'inline-flex';
    } else if (lowerMsg.includes('משתמשים משניים') || lowerMsg.includes('already several users') || lowerMsg.includes('non-system user')) {
        if (errorTitle) errorTitle.innerText = "קיימים משתמשים משניים במכשיר";
        if (errorDesc) {
            errorDesc.innerHTML = `Android חוסמת הגדרת מנהל מכשיר כל עוד קיימים משתמשים נוספים (כגון Dual Messenger, תיקייה מאובטחת, פרופיל עבודה או מרחב פרטי).<br><strong>חזרו למסך החשבונות כדי להסיר את המשתמשים המשניים ונסו שוב.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'inline-flex';
    } else if (lowerMsg.includes('חסמה השבתה') || lowerMsg.includes('מוגנת על ידי היצרן') || lowerMsg.includes('oem')) {
        if (errorTitle) errorTitle.innerText = "יצרן המכשיר חסם השבתת חשבון";
        if (errorDesc) {
            errorDesc.innerHTML = `${escapeHtml(errorMessage)}<br><strong>יש להסיר את החשבון החוסם ידנית בהגדרות המכשיר ולאחר מכן לנסות שוב.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'inline-flex';
    } else if (lowerMsg.includes('there are already some accounts') || lowerMsg.includes('חשבונות פעילים') || lowerMsg.includes('accounts:')) {
        if (errorTitle) errorTitle.innerText = "נמצאו חשבונות פעילים במכשיר";
        if (errorDesc) {
            errorDesc.innerHTML = `הגדרת הניהול נכשלה כי קיימים במכשיר חשבונות פעילים (כגון גוגל, סמסונג, וואטסאפ או רשתות חברתיות).<br><strong>יש להפעיל מצב עקיפה או להסיר את החשבונות בהגדרות המכשיר ולאחר מכן לנסות שוב.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'inline-flex';
    } else if (lowerMsg.includes('already a device owner') || lowerMsg.includes('קיים מנהל מכשיר') || lowerMsg.includes('trying to set the device owner') || lowerMsg.includes('איפוס יצרן')) {
        if (errorTitle) errorTitle.innerText = "קיים כבר מנהל מכשיר במערכת";
        if (errorDesc) {
            const mdmName = appState.activeMdmPackage ? ` (<b>${escapeHtml(appState.activeMdmPackage)}</b>)` : '';
            errorDesc.innerHTML = `המכשיר כבר מנוהל על ידי אפליקציית ניהול אחרת${mdmName}.<br>Android חוסמת הגדרת מנהל נוסף. <strong>נדרש לבצע איפוס יצרן (Factory Reset) למכשיר על מנת להגדירו מחדש.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'none';
    } else if (lowerMsg.includes('insufficient_storage') || lowerMsg.includes('מקום פנוי')) {
        if (errorTitle) errorTitle.innerText = "אין מספיק מקום פנוי במכשיר";
        if (errorDesc) {
            errorDesc.innerHTML = `זיכרון האחסון במכשיר מלא.<br><strong>יש לפנות שטח אחסון על ידי מחיקת קבצים או אפליקציות ולנסות שוב.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'none';
    } else if (lowerMsg.includes('update_incompatible') || lowerMsg.includes('signatures')) {
        if (errorTitle) errorTitle.innerText = "גרסה קודמת חוסמת התקנה";
        if (errorDesc) {
            errorDesc.innerHTML = `קיימת במכשיר גרסה קודמת של LockSuite בעלת חתימה שונה.<br><strong>יש להסיר את האפליקציה הקודמת ידנית מהמכשיר ולנסות שוב.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'none';
    } else if (lowerMsg.includes('unauthorized') || lowerMsg.includes('permission denied')) {
        if (errorTitle) errorTitle.innerText = "נדרש אישור במכשיר";
        if (errorDesc) {
            errorDesc.innerHTML = `המכשיר לא אישר את בקשת החיבור.<br><strong>אנא הביטו במסך המכשיר, סמנו "אפשר תמיד ממחשב זה" ואשרו.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'none';
    } else if (lowerMsg.includes('נותק') || lowerMsg.includes('disconnect') || lowerMsg.includes('not found') || lowerMsg.includes('lost') || lowerMsg.includes('offline')) {
        if (errorTitle) errorTitle.innerText = "המכשיר נותק במהלך ההתקנה";
        if (errorDesc) {
            errorDesc.innerHTML = `חיבור ה-USB עם המכשיר הופסק.<br><strong>ודאו שכבל ה-USB מחובר היטב, חברו את המכשיר מחדש ולחצו 'נסה שוב'.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'none';
    } else if (lowerMsg.includes('timeout') || lowerMsg.includes('פסק זמן')) {
        if (errorTitle) errorTitle.innerText = "פסק זמן בתקשורת עם המכשיר";
        if (errorDesc) {
            errorDesc.innerHTML = `המכשיר לא הגיב בזמן לפקודת ההתקנה.<br><strong>ודאו שהמכשיר דולק והמסך אינו נעול, ולחצו 'נסה שוב'.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'none';
    } else if (lowerMsg.includes('unknown admin') || lowerMsg.includes('רכיב הניהול לא זוהה') || lowerMsg.includes('unknown_admin')) {
        if (errorTitle) errorTitle.innerText = "רכיב הניהול טרם זוהה במערכת";
        if (errorDesc) {
            errorDesc.innerHTML = `רכיב ניהול המכשיר (Device Admin) טרם נרשם במערכת Android או שגרסת המערכת חסמה את הפעלתו.<br><strong>אנא הפעילו מחדש (Restart) את המכשיר ונסו שוב.</strong>`;
        }
        if (btnBackAcc) btnBackAcc.style.display = 'none';
    } else {
        if (errorTitle) {
            errorTitle.textContent = "שגיאה במהלך ההתקנה";
        }
        if (errorDesc) {
            errorDesc.textContent = errorMessage || "חלה תקלה במהלך תהליך ההתקנה וההגדרה.";
        }
        if (btnBackAcc) btnBackAcc.style.display = 'none';
    }
}

/**
 * Resiliently set device owner with component discovery, format variations, and registration retry.
 * Returns { ok, code, raw }.
 */
export async function setDeviceOwnerWithRetry(
    pkg = CONFIG.TARGET_PACKAGE,
    admin = CONFIG.DEVICE_ADMIN,
    { maxAttempts = 6, retryOnAccounts = false, retryDelayMs = 2000 } = {}
) {
    log("מגדיר ניהול מכשיר...", 'info');

    const shortAdmin = admin.startsWith('.') ? admin : `.${admin}`;
    const fullAdminClass = admin.startsWith('.') ? `${pkg}${admin}` : admin;

    const candidateCommands = [
        `dpm set-device-owner ${pkg}/${shortAdmin}`,
        `dpm set-device-owner --user 0 ${pkg}/${shortAdmin}`,
        `dpm set-device-owner ${pkg}/${fullAdminClass}`,
        `dpm set-device-owner --user 0 ${pkg}/${fullAdminClass}`
    ];

    let lastCode = 'unknown';
    let lastRaw = '';

    await wait(1000);

    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
        let shouldRetryAfterLoop = false;

        for (const cmd of candidateCommands) {
            const res = await executeAdbShellRaw(cmd, "הגדרת מנהל מכשיר", true, 30000);
            const raw = res.trimmed || '';
            const code = classifyDpmError(raw);
            lastCode = code;
            lastRaw = raw;

            if (code === 'success') {
                log("מנהל המכשיר הוגדר בהצלחה!", 'success');
                return { ok: true, code: 'success', raw };
            }

            if (code === 'owner_already_set') {
                // Verify whether it's already us
                if (raw.toLowerCase().includes(pkg.toLowerCase())) {
                    log("LockSuite כבר מוגדר כמנהל המכשיר.", 'success');
                    return { ok: true, code: 'owner_already_set', raw };
                }
                return { ok: false, code, raw };
            }

            if (code === 'multiple_users') {
                return { ok: false, code, raw };
            }

            if (code === 'accounts_present') {
                if (retryOnAccounts && attempt < maxAttempts) {
                    shouldRetryAfterLoop = true;
                    break;
                }
                return { ok: false, code, raw };
            }

            if (code === 'unknown_admin') {
                shouldRetryAfterLoop = true;
                continue;
            }
        }

        if (shouldRetryAfterLoop && attempt < maxAttempts) {
            if (lastCode === 'accounts_present') {
                log(`ממתין לסיום עדכון רשימת החשבונות לאחר אתחול (ניסיון ${attempt}/${maxAttempts})...`, 'info');
            } else {
                log(`ממתין להשלמת רישום רכיב הניהול במערכת (ניסיון ${attempt}/${maxAttempts})...`, 'info');
            }
            await wait(retryDelayMs);
        } else {
            break;
        }
    }

    return { ok: false, code: lastCode, raw: lastRaw };
}

/**
 * Grant all runtime, system, and AppOp privileges required by the application.
 * Appends LockSuite accessibility service without overwriting existing enabled services.
 */
export async function grantAllAppPermissions(pkg = CONFIG.TARGET_PACKAGE) {
    log("מעניק הרשאות מערכת וגישה מורחבת...", 'info');

    const a11yTarget = CONFIG.ACCESSIBILITY_SERVICE || `${pkg}/com.ejemplo.locksuite.service.LockSuiteAccessibilityService`;
    let mergedA11y = a11yTarget;
    try {
        const curA11y = await executeAdbShellRaw(
            "settings get secure enabled_accessibility_services",
            "קריאת שירותי נגישות קיימים",
            true,
            8000
        );
        mergedA11y = mergeAccessibilityServices(curA11y.trimmed, a11yTarget);
    } catch (err) {
        console.warn("Could not read current accessibility services, using target only:", err);
    }

    const permissionTasks = [
        // 0. Accessibility Service & Restricted Settings (appends without wiping existing services)
        { cmd: `appops set ${pkg} 10008 allow`, desc: "הרשאת AppOp 10008 (restricted settings legacy)" },
        { cmd: `appops set ${pkg} ACCESS_RESTRICTED_SETTINGS allow`, desc: "הרשאת גישה להגדרות מוגבלות (ACCESS_RESTRICTED_SETTINGS)" },
        { cmd: `settings put secure enabled_accessibility_services "${mergedA11y}"`, desc: "הפעלת שירות נגישות (enabled_accessibility_services)" },
        { cmd: `settings put secure accessibility_enabled 1`, desc: "הפעלת נגישות ראשית (accessibility_enabled = 1)" },

        // 1. System & Secure Settings
        { cmd: `pm grant ${pkg} android.permission.WRITE_SECURE_SETTINGS`, desc: "הרשאת הגדרות מאובטחות (WRITE_SECURE_SETTINGS)" },
        
        // 2. Usage Stats (Access to package usage statistics)
        { cmd: `pm grant ${pkg} android.permission.PACKAGE_USAGE_STATS`, desc: "הרשאת נתוני שימוש (PACKAGE_USAGE_STATS)" },
        { cmd: `appops set ${pkg} GET_USAGE_STATS allow`, desc: "הרשאת AppOp (GET_USAGE_STATS)" },
        { cmd: `appops set ${pkg} PACKAGE_USAGE_STATS allow`, desc: "הרשאת AppOp (PACKAGE_USAGE_STATS)" },

        // 3. Write System Settings
        { cmd: `appops set ${pkg} WRITE_SETTINGS allow`, desc: "הרשאת שינוי הגדרות מערכת (WRITE_SETTINGS)" },

        // 4. Notifications (Android 13+)
        { cmd: `pm grant ${pkg} android.permission.POST_NOTIFICATIONS`, desc: "הרשאת התראות (POST_NOTIFICATIONS)" },

        // 5. Camera (For QR scanning / validation)
        { cmd: `pm grant ${pkg} android.permission.CAMERA`, desc: "הרשאת מצלמה (CAMERA)" },

        // 6. Install Unknown Packages (Package management / updates)
        { cmd: `appops set ${pkg} REQUEST_INSTALL_PACKAGES allow`, desc: "הרשאת התקנת חבילות (REQUEST_INSTALL_PACKAGES)" },

        // 7. Overlay / Draw over other apps (Kiosk & Blocker UI)
        { cmd: `appops set ${pkg} SYSTEM_ALERT_WINDOW allow`, desc: "הרשאת תצוגה מעל יישומים (SYSTEM_ALERT_WINDOW)" },

        // 7b. VPN Activation AppOp (Android pre-authorization helper)
        { cmd: `appops set ${pkg} ACTIVATE_VPN allow`, desc: "הרשאת הפעלת VPN (ACTIVATE_VPN)" },

        // 8. Battery Optimization Exemption (Whitelist for continuous background operation & VPN)
        { cmd: `dumpsys deviceidle whitelist +${pkg}`, desc: "החרגה מחסכון בסוללה (deviceidle whitelist)" },
        { cmd: `cmd deviceidle whitelist +${pkg}`, desc: "החרגה מחסכון בסוללה (cmd deviceidle whitelist)" },

        // 9. Storage permissions (Android 9 and below + All files access for WhatsAppMediaCleaner)
        { cmd: `pm grant ${pkg} android.permission.WRITE_EXTERNAL_STORAGE`, desc: "הרשאת כתיבה לאחסון (WRITE_EXTERNAL_STORAGE)" },
        { cmd: `pm grant ${pkg} android.permission.READ_EXTERNAL_STORAGE`, desc: "הרשאת קריאה מאחסון (READ_EXTERNAL_STORAGE)" },
        { cmd: `appops set ${pkg} MANAGE_EXTERNAL_STORAGE allow`, desc: "הרשאת גישה לקבצים (MANAGE_EXTERNAL_STORAGE)" }
    ];

    for (const task of permissionTasks) {
        try {
            if (task.cmd.includes('enabled_accessibility_services') && (appState.sdkVersion || 0) >= 36) {
                const rawRes = await executeAdbShellRaw(task.cmd, task.desc, true, 12000);
                const low = (rawRes.output || '').toLowerCase();
                if (low.includes('securityexception') || low.includes('exception') || low.includes('error') || low.includes('denied')) {
                    log("אזהרה (Android 16/17): הפעלת שירות הנגישות נחסמה. ודאו ש-Advanced Protection Mode כבוי במכשיר, או הפעילו את LockSuite ידנית בנגישות.", 'warn');
                }
            } else {
                await executeAdbCommand(task.cmd, task.desc, true);
            }
        } catch (err) {
            if (task.cmd.includes('enabled_accessibility_services') && (appState.sdkVersion || 0) >= 36) {
                log("אזהרה (Android 16/17): הפעלת שירות הנגישות נחסמה — ייתכן ש-Advanced Protection Mode פעיל במכשיר.", 'warn');
            }
            console.warn(`Permission grant skipped/failed (${task.desc}):`, err.message || err);
        }
    }
}

function buildDpmFailureMessage(code, raw) {
    if (code === 'multiple_users') {
        return "זוהו משתמשים משניים במכשיר (Dual Messenger / תיקייה מאובטחת / פרופיל עבודה). יש להסירם תחילה.";
    }
    if (code === 'accounts_present') {
        return "קיימים חשבונות פעילים במכשיר שלא ניתן היה לעקוף אוטומטית (או שהמכשיר כולל עדכון אבטחה חדש כמו CVE-2025-48633 / חסימת יצרן). הסירו את החשבונות ידנית בהגדרות המכשיר או השתמשו בהתקנת QR ונסו שוב.";
    }
    if (code === 'unknown_admin') {
        return `רכיב הניהול לא זוהה על ידי המערכת (${raw || 'unknown admin'}).`;
    }
    if (code === 'owner_already_set') {
        return "כבר קיים מנהל מכשיר אחר במערכת. נדרש איפוס יצרן (Factory Reset).";
    }
    if (code === 'security_restriction') {
        return `מערכת Android או היצרן חסמו את הגדרת מנהל המכשיר: ${raw || 'SecurityException'}`;
    }
    if (code === 'cant_set_owner') {
        return `מערכת Android דחתה את הגדרת Device Owner (ייתכן בעקבות חשבונות מוסתרים/תואמים תחת CVE-2025-48633 או מכשיר Android Go לא נתמך): ${raw || "Can't set device owner"}`;
    }
    return `הגדרת מנהל המכשיר נכשלה: ${raw || code}`;
}

/**
 * Level 2 bypass for Android 12–17 (SDK >= 31): pushes the embedded ~3 KB SetupHelper DEX
 * with read-only permissions (0o444) and executes an atomic single-shell transaction:
 *   get -> put 0 -> forceUpdateUserSetupComplete(0) -> dpm set-device-owner -> put ORIG -> forceUpdateUserSetupComplete(0) -> rm
 * Must run BEFORE disabling any authenticator packages so mHasIncompatibleAccounts remains true
 * and bypasses CVE-2025-48633's hasAccountsOnAnyUser() check.
 */
async function runSetupStateBypass(pkg = CONFIG.TARGET_PACKAGE, admin = CONFIG.DEVICE_ADMIN, userId = 0) {
    const dexPath = CONFIG.SETUP_HELPER_DEVICE_PATH || '/data/local/tmp/.locksuite_setup_helper.dex';
    let parsed = null;
    let pushed = false;

    try {
        const dexBytes = getSetupHelperDexBytes();
        const file = new File([dexBytes], 'setup-helper.dex', { type: 'application/octet-stream' });

        // Remove any stale file first so push(0o444) always succeeds cleanly
        try {
            await executeAdbShellRaw(`rm -f '${dexPath}' 2>/dev/null || true`, "ניקוי קובץ עזר קודם", true, 6000);
        } catch (rmErr) {
            console.warn("Pre-cleanup SetupHelper warning:", rmErr);
        }

        const sync = await appState.adbInstance.sync();
        try {
            await sync.push(file, dexPath, 0o644);
            pushed = true;
        } finally {
            await sync.quit();
        }

        const atomicCmd = buildAtomicSetupBypassCommand({
            dexPath,
            targetPackage: pkg,
            deviceAdmin: admin,
            userId
        });

        markSetupStateTouched(true);
        const res = await executeAdbShellRaw(atomicCmd, "הגדרת Device Owner במצב מהיר (Setup-State)", true, 35000);
        parsed = parseAtomicSetupBypassOutput(res.output);
        if (parsed.restoredOk) {
            markSetupStateTouched(false);
        }
        if (!parsed.ok) {
            const rawSnippet = parsed.rawOutput ? parsed.rawOutput.slice(0, 600) : '';
            const diagParts = [
                `stage=${parsed.stage}`,
                `dpmCode=${parsed.dpmCode}`,
                parsed.dryPut ? `dryPut=${parsed.dryPut}` : '',
                parsed.dryHelper ? `dryH=${parsed.dryHelper}` : '',
                parsed.put0 ? `put0=${parsed.put0}` : '',
                parsed.f1 ? `f1=${parsed.f1}` : '',
                parsed.dpmOutput ? `dpm=${parsed.dpmOutput}` : '',
                (parsed.stage === 'unknown' && rawSnippet) ? `raw=${rawSnippet}` : ''
            ].filter(Boolean);
            log(`אבחון Setup-State: ${diagParts.join(' | ')}`, 'warn');
        }
        return parsed;
    } finally {
        const needsRecovery = (!parsed || !parsed.restoredOk) && appState.adbConnected && appState.adbInstance;
        if (needsRecovery) {
            log("מבצע שחזור חירום למצב ההגדרה הראשונית (user_setup_complete)...", 'warn');
            try {
                const origVal = parsed && parsed.orig === '0' ? '0' : '1';
                await executeAdbShellRaw(
                    `settings --user ${userId} put secure user_setup_complete ${origVal}; if [ -f '${dexPath}' ]; then CLASSPATH='${dexPath}' app_process /system/bin com.locksuite.SetupHelper ${userId}; fi; rm -f '${dexPath}' 2>/dev/null || true`,
                    "שחזור חירום Setup-State",
                    true,
                    15000
                );
                markSetupStateTouched(false);
            } catch (recErr) {
                console.error("Emergency Setup-State restore failed:", recErr);
            }
        } else if (pushed && appState.adbConnected && appState.adbInstance) {
            try {
                await executeAdbShellRaw(`rm -f '${dexPath}' 2>/dev/null || true`, "ניקוי קובץ עזר", true, 6000);
            } catch (cleanErr) {
                console.warn("Post-cleanup SetupHelper warning:", cleanErr);
            }
        }
    }
}

export async function runInstallation({ resumeAfterReboot = false } = {}) {
    if (isInstalling) return;
    if (!appState.adbConnected) return showToast("המכשיר אינו מחובר");
    isInstalling = true;
    const btn = document.getElementById('btn-install-start');
    if (btn) btn.disabled = true;

    const btnNewDevice = document.getElementById('btn-new-device');
    if (btnNewDevice) {
        btnNewDevice.style.display = 'none';
        btnNewDevice.disabled = true;
    }

    hideRebootWaitUI();
    clearConsoleLog();
    resetMilestones();
    updateMilestone(1, 'active');
    setInstallHeroState('running', resumeAfterReboot ? "ממשיך התקנה לאחר אתחול..." : "מתחיל בדיקות מקדימות...", "בודק תקינות חיבור ומנהל מכשיר", 5);
    setPhonePanelState('installing', { title: resumeAfterReboot ? "ממשיך לאחר אתחול..." : "מתחיל בדיקות מקדימות...", desc: "בודק תקינות חיבור ומנהל מכשיר", progress: 0.05 });
    updateProgress(0.05);

    const manualBox = document.getElementById('manual-apk-box');
    if (manualBox) manualBox.style.display = 'none';

    const errorBox = document.getElementById('install-error-box');
    if (errorBox) errorBox.style.display = 'none';

    let isApkInstalled = resumeAfterReboot;
    let currentPhase = 1;
    let leftAwaitingReconnect = false;

    try {
        // Defensive device properties fetch so Setup-State and CVE checks never see sdkVersion=0
        if (!appState.sdkVersion) {
            try {
                const propsRes = await executeAdbShellRaw(
                    "getprop ro.build.version.sdk; echo '---'; getprop ro.build.version.release; echo '---'; getprop ro.build.version.security_patch; echo '---'; getprop ro.product.manufacturer",
                    "קריאת פרטי גרסת Android",
                    true,
                    8000
                );
                const parts = String(propsRes.output || '').split('---').map(s => s.trim());
                const parsedSdk = parseInt(parts[0] || '0', 10);
                if (!Number.isNaN(parsedSdk) && parsedSdk > 0) appState.sdkVersion = parsedSdk;
                if (parts[1]) appState.androidRelease = parts[1];
                if (parts[2]) appState.securityPatch = parts[2];
                if (parts[3]) appState.deviceManufacturer = parts[3];
            } catch (propErr) {
                console.warn("Defensive device props fetch warning:", propErr);
            }
        }

        if (resumeAfterReboot) {
            log("ממשיך תהליך התקנה לאחר אתחול המכשיר...", 'info');
            const mdmStatus = await checkDeviceMdmAndPackageStatus(CONFIG.TARGET_PACKAGE);
            if (!mdmStatus.isLockSuiteInstalled && !mdmStatus.isLockSuiteDeviceOwner) {
                clearPostRebootState();
                throw new Error("לא נמצאה התקנה קודמת של LockSuite במכשיר. יש להתחיל את ההתקנה מחדש.");
            }
            [1, 2, 3, 4].forEach(i => updateMilestone(i, 'done'));
            isApkInstalled = true;
            currentPhase = 5;
            updateMilestone(5, 'active');
            updateProgress(0.80);

            activeRebootAbort = new AbortController();
            showRebootWaitUI(2, "ממתין לסיום האתחול ולפתיחת המסך...", "וודאו שהמכשיר דולק ופתחו את נעילת המסך כדי להשלים את ההתקנה.");
            setInstallHeroState('running', "ממתין לסיום אתחול ופתיחת מסך...", "המכשיר משלים את רענון רשימת החשבונות", 82);

            const booted = await waitForBootCompleted(
                CONFIG.BOOT_COMPLETE_TIMEOUT_MS,
                (msg) => showRebootWaitUI(2, "ממתין לסיום אתחול המכשיר...", msg),
                activeRebootAbort.signal
            );
            if (!booted) {
                throw new Error("פסק זמן בהמתנה לסיום אתחול המכשיר.");
            }

            const unlocked = await waitForScreenUnlock(
                CONFIG.SCREEN_UNLOCK_TIMEOUT_MS,
                (msg) => showRebootWaitUI(2, "פתחו את נעילת המסך במכשיר", msg),
                activeRebootAbort.signal
            );
            if (!unlocked) {
                throw new Error("המסך לא נפתח בזמן. אנא פתחו את נעילת המסך ולחצו 'המשך לאחר אתחול'.");
            }

            showRebootWaitUI(3, "משלים את הגדרת LockSuite...", "ממתין לעדכון שירות החשבונות של Android...");
            setInstallHeroState('running', "משלים הגדרת Device Owner...", "ממתין 3.5 שניות לעדכון מערכת Android", 85);
            await wait(3500);

            const res = await setDeviceOwnerWithRetry(CONFIG.TARGET_PACKAGE, CONFIG.DEVICE_ADMIN, {
                maxAttempts: 6,
                retryOnAccounts: true,
                retryDelayMs: 3000
            });

            hideRebootWaitUI();
            activeRebootAbort = null;
            appState.awaitingReboot = false;
            clearPostRebootState();

            // Always restore disabled authenticators immediately after DO attempt
            await restoreAccounts();

            if (!res.ok) {
                throw new Error(buildDpmFailureMessage(res.code, res.raw));
            }
        } else {
            // 1. Pre-checks: Dynamic check of device owner, foreign MDMs, and secondary users
            currentPhase = 1;
            log("בודק מנהל מכשיר, משתמשים משניים ותקינות מקדימה...", 'info');
            const mdmStatus = await checkDeviceMdmAndPackageStatus(CONFIG.TARGET_PACKAGE);

            if (mdmStatus.isOtherMdmActive && mdmStatus.activeMdmPackage && mdmStatus.activeMdmPackage !== 'null') {
                const foreignPkg = mdmStatus.activeMdmPackage || "לא מזוהה";
                throw new Error(`קיים מנהל מכשיר (MDM) אחר על המכשיר (${foreignPkg}). מערכת Android אינה מאפשרת הגדרת מנהל נוסף ללא איפוס יצרן (Factory Reset).`);
            }

            if (mdmStatus.isLockSuiteDeviceOwner) {
                log("LockSuite כבר מותקן ומוגדר כמנהל המכשיר (Device Owner) בהצלחה!", 'success');
                updateMilestone(1, 'done');
                updateProgress(0.50);

                log("מאמת ומעניק הרשאות מערכת...", 'info');
                updateMilestone(5, 'active');
                setInstallHeroState('running', "מאמת הרשאות מערכת...", "מוודא הרשאות ניהול מאובטחות", 70);
                updateProgress(0.70);
                await grantAllAppPermissions(CONFIG.TARGET_PACKAGE);
                updateMilestone(5, 'done');

                updateMilestone(6, 'active');
                setInstallHeroState('running', "מפעיל שירותי הגנה והאפליקציה...", "מפעיל Watchdog, VPN ונגישות במכשיר", 90);
                updateProgress(0.90);
                log("מפעיל שירותי הגנה ו-LockSuite...", 'info');
                try {
                    await executeAdbCommand(`am start-foreground-service -n ${CONFIG.TARGET_PACKAGE}/.service.WatchdogForegroundService || am startservice -n ${CONFIG.TARGET_PACKAGE}/.service.WatchdogForegroundService`, "הפעלת שירות Watchdog", true);
                } catch (svcErr) {
                    console.warn("Watchdog start warning:", svcErr);
                }
                await executeAdbCommand(`am start -n ${CONFIG.TARGET_PACKAGE}/.ui.auth.LoginActivity`, "הפעלת אפליקציה");
                updateMilestone(6, 'done');

                [2, 3, 4].forEach(i => updateMilestone(i, 'done'));
                updateProgress(1.0);
                setInstallHeroState('success', "LockSuite כבר מותקן ומוגדר כמנהל המכשיר!", "LockSuite פעיל ומוכן לשימוש.", 100);
                log("ההתקנה וההגדרה הושלמו בהצלחה!", 'success');
                showToast("LockSuite כבר מוגדר ופעיל!");

                if (btnNewDevice) {
                    btnNewDevice.style.display = 'inline-flex';
                    btnNewDevice.disabled = false;
                }
                setPhonePanelState('success');
                return;
            }

            // Secondary users block Device Owner regardless of accounts
            const secondaryUsers = await getSecondaryUsers();
            if (secondaryUsers.length > 0) {
                const ids = secondaryUsers.map(u => `${u.id}${u.name ? ` (${u.name})` : ''}`).join(', ');
                throw new Error(`זוהו משתמשים משניים במכשיר (${ids}). יש לחזור למסך חשבונות ולהסירם תחילה.`);
            }

            if (mdmStatus.isLockSuiteInstalled) {
                log("LockSuite מותקן במכשיר. ממשיך בהגדרת ניהול המכשיר (Device Owner)...", 'info');
            }

            updateMilestone(1, 'done');

            // 2. Load APK (10% - 35%) — accounts/services are still untouched here
            currentPhase = 2;
            updateMilestone(2, 'active');
            setInstallHeroState('running', "מוריד את קובץ ההתקנה...", "טוען ומאמת את חבילת ההתקנה", 15);

            if (!apkBlob) {
                log("מתחיל בטעינת קובץ ההתקנה...", 'info');
                let lastReportedPercent = -1;
                await fetchApkBlobWithFallbacks((received, total, sourceName) => {
                    if (total > 0) {
                        const ratio = received / total;
                        const overallProgress = 0.10 + ratio * 0.25;
                        updateProgress(overallProgress);
                        const percent = Math.round(ratio * 100);
                        setInstallHeroState('running', `מוריד קובץ מ-${sourceName}...`, `${formatBytes(received)} / ${formatBytes(total)} (${percent}%)`, overallProgress * 100);
                        if (percent % 25 === 0 && percent !== lastReportedPercent) {
                            lastReportedPercent = percent;
                            log(`מוריד: ${formatBytes(received)} / ${formatBytes(total)} (${percent}%)`, 'info');
                        }
                    } else {
                        updateProgress(0.20);
                    }
                });
            }

            updateMilestone(2, 'done');
            updateProgress(0.35);

            // 3. Push APK to Device (35% - 65%)
            currentPhase = 3;
            updateMilestone(3, 'active');
            setInstallHeroState('running', "מעביר את הקובץ למכשיר...", "מעביר את קובץ ההתקנה אל המכשיר", 35);
            log("מעביר קובץ התקנה למכשיר...", 'info');

            try {
                const sync = await appState.adbInstance.sync();
                const file = new File([apkBlob], "app.apk");
                await sync.push(file, "/data/local/tmp/app.apk", 0o644, (s, t) => {
                    if (t > 0) {
                        const ratio = s / t;
                        const overallProgress = 0.35 + ratio * 0.30;
                        updateProgress(overallProgress);
                        setInstallHeroState('running', "מעביר קובץ למכשיר...", `${formatBytes(s)} / ${formatBytes(t)} (${Math.round(ratio * 100)}%)`, overallProgress * 100);
                    }
                });
                await sync.quit();
            } catch (syncErr) {
                throw new Error(`שגיאה בהעברת הקובץ למכשיר: ${syncErr.message || 'העברת הנתונים נפסקה'}`);
            }

            updateMilestone(3, 'done');
            await wait(1000);

            // 4. Install APK (65% - 80%)
            currentPhase = 4;
            updateMilestone(4, 'active');
            setInstallHeroState('running', "מתקין את LockSuite במכשיר...", "מבצע התקנה", 65);
            updateProgress(0.65);

            log("מתקין את LockSuite במכשיר...", 'info');
            const installResult = await executeAdbCommand(`pm install -r -g "/data/local/tmp/app.apk"`, "התקנת אפליקציה");
            if (installResult.toLowerCase().includes('failure') || installResult.toLowerCase().includes('error')) {
                throw new Error("התקנת האפליקציה נכשלה: " + installResult.trim());
            }
            isApkInstalled = true;
            updateMilestone(4, 'done');
            await wait(1000);

            // 5. Set Device Owner (4-Level Cascade) & Grant Permissions (80% - 95%)
            currentPhase = 5;
            updateMilestone(5, 'active');
            setInstallHeroState('running', "מגדיר ניהול ראשי (שלב 1/4)...", "מנסה הפעלת Device Owner ישירות", 80);
            updateProgress(0.80);

            // Level 1: Direct activation
            let doRes = await setDeviceOwnerWithRetry(CONFIG.TARGET_PACKAGE, CONFIG.DEVICE_ADMIN, {
                maxAttempts: 4,
                retryOnAccounts: false
            });

            if (doRes.ok) {
                log("Device Owner הופעל בהצלחה (שלב 1 — ישיר)!", 'success');
            } else if (doRes.code === 'accounts_present' || doRes.code === 'cant_set_owner') {
                let setupBypassFailure = null;
                if (!appState.setupCompatConfig) {
                    appState.setupCompatConfig = await loadSetupCompatConfig();
                }
                const isCvePatched = isCve202548633Patched(appState.sdkVersion, appState.securityPatch);
                const setupCompat = evaluateSetupStateCompatibility({
                    sdkVersion: appState.sdkVersion,
                    securityPatch: appState.securityPatch,
                    manufacturer: appState.deviceManufacturer,
                    compatConfig: appState.setupCompatConfig
                });
                const triedSetupState = setupCompat.allowed;

                if (!triedSetupState && canUseSetupStateBypass(appState.sdkVersion)) {
                    log(`שלב 2 (Setup-State) דולג לפי כלל תאימות (${setupCompat.reason}${setupCompat.ruleId ? `: ${setupCompat.ruleId}` : ''}).`, 'warn');
                }

                // Level 2: Setup-State bypass (forceUpdateUserSetupComplete) on Android 12–17 (SDK >= 31).
                // Includes a non-mutating Dry-Run pre-check BEFORE ever writing user_setup_complete=0.
                // Non-destructive (0 apps disabled, 0 data deleted, 0 reboots), so ALWAYS try automatically
                // when allowed by setup-compat.json. Must run with authenticators enabled so
                // hasIncompatibleAccountsOnAnyUser() remains true (bypasses CVE-2025-48633).
                if (triedSetupState) {
                    if (appState.disabledPackages.length > 0) {
                        log("משחזר רכיבים מושבתים לפני מצב מהיר (Setup-State)...", 'info');
                        await restoreAccounts();
                    }

                    log("זוהו חשבונות פעילים. שלב 2: מבצע בדיקה יבשה (Dry-Run) ומצב מהיר (Setup-State) ללא השבתת אפליקציות וללא אתחול...", 'info');
                    setInstallHeroState('running', "מגדיר Device Owner במצב מהיר (שלב 2/4)...", "בדיקה יבשה בטוחה — ללא מחיקה וללא אתחול", 82);
                    updateProgress(0.82);

                    try {
                        const setupRes = await runSetupStateBypass(CONFIG.TARGET_PACKAGE, CONFIG.DEVICE_ADMIN, 0);
                        if (setupRes.ok) {
                            const isForeignOwner = setupRes.dpmCode === 'owner_already_set' &&
                                !String(setupRes.dpmOutput || '').toLowerCase().includes(CONFIG.TARGET_PACKAGE.toLowerCase());
                            if (isForeignOwner) {
                                doRes = { ok: false, code: 'owner_already_set', raw: setupRes.dpmOutput };
                            } else {
                                doRes = { ok: true, code: setupRes.dpmCode, raw: setupRes.dpmOutput };
                                log("Device Owner הופעל בהצלחה (שלב 2 — ללא השבתת אפליקציות וללא אתחול)!", 'success');
                            }
                        } else {
                            setupBypassFailure = setupRes;
                            if (!setupRes.restoredOk) {
                                log("אזהרה: לא אומת שחזור user_setup_complete — אם כפתור הבית או ההתראות לא מגיבים, בצעו הפעלה מחדש למכשיר.", 'warn');
                            }
                            if (setupRes.isXiaomiSecurityBlock) {
                                log("שלב 2 נעצר בבדיקה יבשה (ללא שינוי במכשיר) עקב אבטחת Xiaomi/HyperOS: יש להפעיל 'ניפוי באגים ב-USB (הגדרות אבטחה)' באפשרויות מפתחים.", 'warn');
                            } else if (setupRes.stage === 'dry_helper_fail') {
                                log(`שלב 2 נעצר בבדיקה יבשה (ללא שינוי במצב המכשיר): ${setupRes.dryHelper || setupRes.rawOutput || 'שגיאת Binder'}`, 'warn');
                            } else if (setupRes.stage === 'helper_fail') {
                                log(`שלב 2 לא נתמך במכשיר זה (helper): ${setupRes.f1 || setupRes.rawOutput || 'שגיאת Binder'}`, 'warn');
                            } else if (
                                setupRes.dpmCode === 'multiple_users' ||
                                setupRes.dpmCode === 'owner_already_set' ||
                                setupRes.dpmCode === 'security_restriction'
                            ) {
                                doRes = { ok: false, code: setupRes.dpmCode, raw: setupRes.dpmOutput };
                            } else {
                                log(`שלב 2 לא הצליח (${setupRes.stage} / ${setupRes.dpmCode}): ${setupRes.dpmOutput || setupRes.dryPut || setupRes.dryHelper || setupRes.put0 || setupRes.f1 || setupRes.rawOutput || 'ללא פירוט'}`, 'warn');
                            }
                        }
                    } catch (setupErr) {
                        setupBypassFailure = { stage: 'exception', dpmOutput: setupErr.message || String(setupErr), isXiaomiSecurityBlock: false, rawOutput: setupErr.message || String(setupErr) };
                        log(`שלב 2 נכשל (חריגה): ${setupErr.message || setupErr}`, 'warn');
                    }
                }

                // Level 3 & 4: Temporarily disable authenticators (fallback only on unpatched builds when bypassMode is enabled)
                if (!doRes.ok && (doRes.code === 'accounts_present' || doRes.code === 'cant_set_owner')) {
                    const setupDetail = setupBypassFailure?.dpmOutput || setupBypassFailure?.dryHelper || setupBypassFailure?.dryPut || setupBypassFailure?.f1 || setupBypassFailure?.put0 || setupBypassFailure?.rawOutput || '';
                    if (isCvePatched) {
                        if (setupBypassFailure?.isXiaomiSecurityBlock) {
                            throw new Error("מכשיר Xiaomi/HyperOS חסם את שלב 2 כי 'ניפוי באגים ב-USB (הגדרות אבטחה)' כבוי. הפעילו אפשרות זו באפשרויות מפתחים ונסו שוב, או הסירו חשבונות ידנית.");
                        }
                        const patchInfo = appState.securityPatch ? ` (אבטחה ${appState.securityPatch})` : '';
                        throw new Error(`המצב המהיר נחסם במכשיר זה${setupDetail ? ` (${setupDetail})` : ''}, והמערכת כוללת עדכון אבטחה CVE-2025-48633${patchInfo} שחוסם את שיטת ההשבתה הישנה. חזרו למסך החשבונות ולחצו "פתח הגדרות חשבונות במכשיר" (עם מעקב אוטומטי בזמן אמת) או השתמשו בהתקנת QR.`);
                    }

                    if (!appState.bypassMode || doRes.code === 'cant_set_owner') {
                        if (setupBypassFailure?.isXiaomiSecurityBlock) {
                            throw new Error("מכשיר Xiaomi/HyperOS חסם את שלב 2 כי 'ניפוי באגים ב-USB (הגדרות אבטחה)' כבוי. הפעילו אפשרות זו באפשרויות מפתחים ונסו שוב, או הסירו חשבונות ידנית.");
                        }
                        if (triedSetupState && setupDetail) {
                            throw new Error(`המצב המהיר נחסם במכשיר זה (${setupDetail}). חזרו למסך החשבונות להפעלת עקיפה מלאה או להסרת חשבונות ידנית, או השתמשו בהתקנת QR.`);
                        }
                        throw new Error(buildDpmFailureMessage(doRes.code, doRes.raw));
                    }

                    log("שלב 3: משבית זמנית שירותי אימות (ללא מחיקת נתונים)...", 'warn');
                    setInstallHeroState('running', "משבית זמנית שירותי אימות (שלב 3/4)...", "הנתונים והחשבונות אינם נמחקים", 83);

                    const disableOutcome = await disableAuthenticatorsForInstall((idx, total, pkg) => {
                        setInstallHeroState('running', `משבית זמנית (${idx}/${total})...`, pkg, 83);
                    });

                    log(`הושבתו ${disableOutcome.disabled.length} רכיבים זמנית (דולגו/נחסמו: ${disableOutcome.skipped.length}).`, 'info');
                    await wait(1500);

                    if (disableOutcome.disabled.length > 0) {
                        doRes = await setDeviceOwnerWithRetry(CONFIG.TARGET_PACKAGE, CONFIG.DEVICE_ADMIN, {
                            maxAttempts: 2,
                            retryOnAccounts: false
                        });
                    }

                    if (doRes.ok) {
                        log("Device Owner הופעל בהצלחה (שלב 3 — ללא אתחול)!", 'success');
                    } else if (doRes.code === 'accounts_present') {
                        // Level 4: Reboot cache refresh (only Android 14/15 without 2025-12-01 patch)
                        const decision = shouldAttemptLevel3Reboot({
                            sdkVersion: appState.sdkVersion,
                            securityPatch: appState.securityPatch,
                            allowAutoReboot: appState.allowAutoReboot,
                            dpmErrorCode: doRes.code,
                            disabledPackages: disableOutcome.disabled,
                            skippedPackages: disableOutcome.skipped,
                            activeAccountPackages: disableOutcome.plan.activeAccountPackages
                        });

                        if (!decision.shouldReboot) {
                            await restoreAccounts();
                            if (decision.reason === 'android_16_patched_cve_2025_48633' || decision.reason === 'security_patch_cve_2025_48633') {
                                throw new Error("המערכת כוללת עדכון אבטחה CVE-2025-48633 שחוסם את שיטת ההשבתה והאתחול. חזרו למסך החשבונות והסירו חשבונות ידנית (מעקב אוטומטי) או השתמשו בהתקנת QR.");
                            }
                            if (decision.reason === 'active_authenticator_blocked_by_oem') {
                                throw new Error(`מערכת היצרן (OEM) חסמה השבתה של רכיב חשבון פעיל: ${decision.blockingSkipped.join(', ')}.`);
                            }
                            if (decision.reason === 'reboot_disabled_by_user') {
                                throw new Error("Android 14/15 שומרת את החשבונות בזיכרון המטמון עד לאתחול המכשיר. הפעילו את האפשרות לאתחול אוטומטי או הסירו חשבונות ידנית.");
                            }
                            if (decision.reason === 'nothing_disabled') {
                                throw new Error("לא ניתן היה להשבית אף שירות אימות במכשיר (המערכת חסמה השבתה).");
                            }
                            throw new Error(buildDpmFailureMessage(doRes.code, doRes.raw));
                        }

                        // Execute Level 4 Reboot + Reconnect + Boot + Unlock + Retry DO
                        log("החשבונות עדיין שמורים במטמון של Android 14/15. שלב 4: מאתחל את המכשיר לרענון המטמון...", 'warn');
                        appState.awaitingReboot = true;
                        savePostRebootState({ isApkInstalled: true });
                        activeRebootAbort = new AbortController();

                        showRebootWaitUI(
                            1,
                            "שלב 4: מאתחל את המכשיר...",
                            "המכשיר יופעל מחדש כעת. השאירו את כבל ה-USB מחובר. החיבור יחודש אוטומטית.",
                            true
                        );
                        setInstallHeroState('running', "מאתחל מכשיר לרענון חשבונות (שלב 4/4)...", "השאירו את כבל ה-USB מחובר", 84);

                        await rebootDevice();
                        await wait(5000);

                        const reconnected = await waitForUsbReconnectAndConnect({
                            timeoutMs: CONFIG.REBOOT_RECONNECT_TIMEOUT_MS,
                            onStatus: (msg) => showRebootWaitUI(1, "ממתין לחיבור המכשיר לאחר אתחול...", msg, true),
                            signal: activeRebootAbort.signal
                        });

                        if (!reconnected) {
                            if (activeRebootAbort?.signal?.aborted) {
                                return;
                            }
                            leftAwaitingReconnect = true;
                            log("המכשיר לא חזר להתחבר בזמן. מצב השחזור וההמשך נשמר — חברו את ה-USB ולחצו 'המשך לאחר אתחול' או 'שחזר רכיבים כעת'.", 'warn');
                            showRebootWaitUI(
                                1,
                                "המכשיר לא התחבר אוטומטית",
                                "נתקו וחברו את כבל ה-USB (ופתחו את נעילת המסך), ואז לחצו 'חבר מחדש לאחר אתחול' או חזרו לכאן ולחצו 'המשך לאחר אתחול'.",
                                true
                            );
                            setInstallHeroState('error', "ממתין לחיבור מחדש לאחר אתחול", "אל תדאגו — לחצו 'חבר מחדש לאחר אתחול' או 'שחזר רכיבים כעת'.", 84);
                            if (typeof window !== 'undefined' && window.updateRescueBanner) {
                                window.updateRescueBanner();
                            }
                            return;
                        }

                        showRebootWaitUI(2, "המכשיר התחבר! ממתין לסיום עליית המערכת...", "וודאו שהמסך דולק.");
                        const booted = await waitForBootCompleted(
                            CONFIG.BOOT_COMPLETE_TIMEOUT_MS,
                            (msg) => showRebootWaitUI(2, "ממתין לסיום אתחול המכשיר...", msg),
                            activeRebootAbort.signal
                        );
                        if (!booted) {
                            if (activeRebootAbort?.signal?.aborted) return;
                            throw new Error("פסק זמן בהמתנה לסיום אתחול המכשיר.");
                        }

                        const unlocked = await waitForScreenUnlock(
                            CONFIG.SCREEN_UNLOCK_TIMEOUT_MS,
                            (msg) => showRebootWaitUI(2, "אנא פתחו את נעילת המסך במכשיר", msg),
                            activeRebootAbort.signal
                        );
                        if (!unlocked) {
                            if (activeRebootAbort?.signal?.aborted) return;
                            throw new Error("המסך נשאר נעול זמן רב מדי. פתחו את המסך ולחצו 'המשך לאחר אתחול' בבאנר למעלה.");
                        }

                        showRebootWaitUI(3, "משלים הפעלת Device Owner...", "ממתין לעדכון רשימת החשבונות ב-Android לאחר פתיחת המסך...");
                        setInstallHeroState('running', "ממתין לעדכון Android לאחר אתחול...", "מנסה הפעלת Device Owner", 86);
                        await wait(3500);

                        doRes = await setDeviceOwnerWithRetry(CONFIG.TARGET_PACKAGE, CONFIG.DEVICE_ADMIN, {
                            maxAttempts: 6,
                            retryOnAccounts: true,
                            retryDelayMs: 3000
                        });

                        hideRebootWaitUI();
                        activeRebootAbort = null;
                        appState.awaitingReboot = false;
                        clearPostRebootState();

                        // Always restore immediately after Level 4 attempt
                        await restoreAccounts();

                        if (doRes.ok) {
                            log("Device Owner הופעל בהצלחה (שלב 4 — לאחר אתחול)!", 'success');
                        }
                    }
                }
            }

            if (!doRes.ok) {
                throw new Error(buildDpmFailureMessage(doRes.code, doRes.raw));
            }
        }

        // Anti-Quiet-Failure: Deep verify device owner status
        log("מאמת הגדרת מנהל מכשיר...", 'info');
        try {
            const verifyOwner = await executeAdbCommand("dumpsys device_policy", "אימות מנהל מכשיר", true);
            if (!verifyOwner.includes(CONFIG.TARGET_PACKAGE)) {
                throw new Error("הגדרת מנהל המכשיר נדחתה על ידי Android. ייתכן שחשבונות שלא הוסרו חוסמים את הפעולה.");
            }
        } catch (verifyErr) {
            if (verifyErr.message.includes("נדחתה על ידי Android")) {
                throw verifyErr;
            }
            console.warn("Device policy verification warning:", verifyErr);
        }

        // Ensure all temporarily disabled packages are re-enabled before launching app
        if (appState.disabledPackages.length > 0) {
            await restoreAccounts();
        }

        updateProgress(0.90);
        await grantAllAppPermissions(CONFIG.TARGET_PACKAGE);
        updateMilestone(5, 'done');

        // 5b. Apply custom .locksuite preset (if loaded from Preset Studio or file)
        let presetSummarySuffix = '';
        if (appState.loadedPreset && appState.loadedPreset.json && window.LockSuitePresetCodec) {
            setInstallHeroState('running', "מחיל פרופיל מותאם (.locksuite)...", "מגדיר מדיניות, חנות ו-PIN", 93);
            log("מחיל פרופיל מותאם אישית דרך PresetProvisioningReceiver...", 'info');
            try {
                const codec = window.LockSuitePresetCodec;
                const receiver = `${CONFIG.TARGET_PACKAGE}/.receiver.PresetProvisioningReceiver`;
                const action = `${CONFIG.TARGET_PACKAGE}.action.APPLY_INSTALL_PRESET`;
                const b64 = codec.utf8ToBase64(appState.loadedPreset.json);
                let out = '';
                if (b64.length <= 58000) {
                    const cmd = `am broadcast -n ${receiver} -a ${action} -f 32 --es preset_b64 '${b64}'`;
                    out = await executeAdbCommand(cmd, "החלת פרופיל מותאם", true, 45000);
                } else {
                    const remoteDir = `/storage/emulated/0/Android/data/${CONFIG.TARGET_PACKAGE}/files`;
                    const remotePath = `${remoteDir}/locksuite_install_preset.json`;
                    const utf8Bytes = codec.utf8ToBytes(appState.loadedPreset.json);
                    const shaHex = codec.sha256Hex(utf8Bytes);
                    await executeAdbCommand(`mkdir -p '${remoteDir}'`, "הכנת תיקיית פרופיל", true, 10000);
                    const file = new File([utf8Bytes], 'locksuite_install_preset.json', { type: 'application/json' });
                    const sync = await appState.adbInstance.sync();
                    try {
                        await sync.push(file, remotePath, 0o644);
                    } finally {
                        await sync.quit();
                    }
                    const fileCmd = `am broadcast -n ${receiver} -a ${action} -f 32 --es preset_path '${remotePath}' --es preset_sha256 '${shaHex}'`;
                    out = await executeAdbCommand(fileCmd, "החלת פרופיל מותאם (קובץ)", true, 45000);
                }
                const mRes = String(out || '').match(/result=(-?\d+)/);
                const mData = String(out || '').match(/data="([^"]*)"/);
                const resCode = mRes ? Number(mRes[1]) : 0;
                const resData = mData ? mData[1] : String(out || '').trim();
                if (resCode === 1) {
                    const pinMatch = resData.match(/pin=([A-Z_]+)/);
                    const pinStatus = pinMatch ? pinMatch[1] : 'NONE';
                    appState.lastPresetResult = { ok: true, presetName: appState.loadedPreset.summary?.presetName || '', pinStatus, raw: resData };
                    codec.clearHandoffPreset();
                    appState.presetFromHandoff = false;
                    presetSummarySuffix = ` · פרופיל: ${appState.lastPresetResult.presetName} (PIN: ${pinStatus})`;
                    log(`פרופיל מותאם הוחל בהצלחה: ${resData}`, 'success');
                } else {
                    appState.lastPresetResult = { ok: false, raw: resData };
                    log(`אזהרה: החלת הפרופיל המותאם נכשלה (${resData}). Device Owner נשמר תקין.`, 'warn');
                }
            } catch (presetErr) {
                appState.lastPresetResult = { ok: false, raw: presetErr.message || String(presetErr) };
                log(`אזהרה: שגיאה בהחלת פרופיל מותאם (${presetErr.message}). Device Owner נשמר תקין.`, 'warn');
            }
        }

        // 6. Start Protection Services & Launch App (95% - 100%)
        currentPhase = 6;
        updateMilestone(6, 'active');
        setInstallHeroState('running', "מפעיל שירותי הגנה והאפליקציה...", "מפעיל Watchdog, סינון VPN ונגישות", 95);
        updateProgress(0.95);

        log("מפעיל שירותי הגנה ו-LockSuite...", 'info');
        try {
            await executeAdbCommand(`am start-foreground-service -n ${CONFIG.TARGET_PACKAGE}/.service.WatchdogForegroundService || am startservice -n ${CONFIG.TARGET_PACKAGE}/.service.WatchdogForegroundService`, "הפעלת שירות Watchdog", true);
        } catch (svcErr) {
            console.warn("Watchdog start warning:", svcErr);
        }
        await executeAdbCommand(`am start -n ${CONFIG.TARGET_PACKAGE}/.ui.auth.LoginActivity`, "הפעלת אפליקציה");

        updateMilestone(6, 'done');
        updateProgress(1.0);
        setInstallHeroState('success', "ההתקנה וההגדרה הושלמו בהצלחה!", `LockSuite הוגדר כמנהל המכשיר ומוכן לשימוש.${presetSummarySuffix}`, 100);
        log("ההתקנה וההגדרה הושלמו בהצלחה!", 'success');
        showToast("ההתקנה הסתיימה בהצלחה!");

        if (btnNewDevice) {
            btnNewDevice.style.display = 'inline-flex';
            btnNewDevice.disabled = false;
        }
        appState.bypassMode = false;
        setPhonePanelState('success');

    } catch (e) {
        if (leftAwaitingReconnect) {
            return;
        }
        hideRebootWaitUI();
        activeRebootAbort = null;
        appState.awaitingReboot = false;

        log(`שגיאה בתהליך: ${e.message}`, 'error');
        showToast("ההתקנה נכשלה");

        if (btnNewDevice) {
            btnNewDevice.style.display = 'none';
            btnNewDevice.disabled = true;
        }

        if (currentPhase >= 1 && currentPhase <= 6) {
            updateMilestone(currentPhase, 'error');
        }
        setInstallHeroState('error', "ההתקנה נכשלה", e.message || "חלה תקלה במהלך תהליך ההתקנה.", undefined);
        setPhonePanelState('error', { desc: e.message || "חלה תקלה במהלך תהליך ההתקנה." });

        // Rollback unmanaged state & restore disabled packages only when connected and not waiting for reboot
        if (appState.adbConnected && !appState.postRebootPending) {
            await rollbackInstallation(isApkInstalled);
        }

        showInstallationFailureUI(e.message);

        const isApkError = e.message.includes('APK') || e.message.includes('קובץ') || e.message.includes('הורד') || e.message.includes('רשת');
        if (!apkBlob && isApkError && manualBox) {
            manualBox.style.display = 'block';
        }
    } finally {
        isInstalling = false;
        if (!leftAwaitingReconnect && !appState.awaitingReboot) {
            activeRebootAbort = null;
            if (appState.adbConnected && appState.disabledPackages.length > 0) {
                await restoreAccounts();
            }
        }
        if (btn) btn.disabled = false;
        if (typeof window !== 'undefined' && window.updateRescueBanner) {
            window.updateRescueBanner();
        }
    }
}

