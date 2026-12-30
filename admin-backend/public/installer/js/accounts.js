import { appState, saveSessionState, clearSessionState, restoreSessionState } from './state.js?v=2.2.2';
import { executeAdbCommand, executeAdbShellRaw, wait, checkDeviceMdmAndPackageStatus } from './adb-client.js?v=2.2.2';
import { log, showToast, updateStatusBadge, navigateTo } from './ui.js?v=2.2.2';
import { CONFIG, PROTECTED_PACKAGES, KNOWN_OFFENDERS, ACCOUNT_PKG_MAP } from './config.js?v=2.2.2';
import {
    VALID_PKG_RE,
    escapeHtml,
    parseUsersOutput,
    parseQueryServicesPackages,
    parsePackageListOutput,
    resolvePackageForAccountType,
    buildBypassPlan,
    isCve202548633Patched,
    canUseSetupStateBypass,
    evaluateSetupStateCompatibility
} from './bypass-logic.js?v=2.2.2';

// --- Modern Standard CDN-Delivered Brand Logos & Material 3 System ---
function brandLogo(cdnUrl, fallbackM3Icon, altText, fallbackClass = '') {
    return `<img src="${cdnUrl}" alt="${altText}" class="brand-icon-img" loading="lazy" onerror="this.outerHTML='<span class=\\'material-symbols-rounded ${fallbackClass}\\'>${fallbackM3Icon}</span>'" />`;
}

// Authentic Modern Mobile App Icons (Matching Android System Settings)
const SAMSUNG_SVG = `<svg class="brand-icon-svg" viewBox="0 0 48 48" width="30" height="30" xmlns="http://www.w3.org/2000/svg">
  <ellipse cx="24" cy="24" rx="20" ry="11.5" fill="none" stroke="#ffffff" stroke-width="2.6" transform="rotate(-15 24 24)"/>
  <text x="24" y="27.5" fill="#ffffff" font-family="'Roboto', 'Segoe UI', Arial, sans-serif" font-weight="900" font-size="6.8" text-anchor="middle" letter-spacing="1.2">SAMSUNG</text>
</svg>`;

const OUTLOOK_SVG = `<svg class="brand-icon-svg" viewBox="0 0 48 48" width="30" height="30" xmlns="http://www.w3.org/2000/svg">
  <path fill="#28a8ea" d="M38 12H25v24h13c1.1 0 2-.9 2-2V14c0-1.1-.9-2-2-2z"/>
  <path fill="#005a9e" d="m25 24 15 8-15 4V24z"/>
  <path fill="#50d9ff" d="m25 12 15 8-15 4V12z"/>
  <rect x="8" y="13" width="20" height="22" rx="4.5" fill="#0078d4" stroke="#ffffff" stroke-width="1.8"/>
  <circle cx="18" cy="24" r="5" fill="#ffffff"/>
  <circle cx="18" cy="24" r="2.7" fill="#0078d4"/>
</svg>`;

const TEAMS_SVG = `<svg class="brand-icon-svg" viewBox="0 0 48 48" width="30" height="30" xmlns="http://www.w3.org/2000/svg">
  <path fill="#7b83eb" d="M32 16a4 4 0 1 0 0-8 4 4 0 0 0 0 8zm-2 4h4a4 4 0 0 1 4 4v7h-8v-11z"/>
  <path fill="#505ac9" d="M22 14a5 5 0 1 0 0-10 5 5 0 0 0 0 10zm-3 5h6a5 5 0 0 1 5 5v12H14V24a5 5 0 0 1 5-5z"/>
  <rect x="6" y="16" width="18" height="20" rx="3.5" fill="#464775" stroke="#ffffff" stroke-width="1.5"/>
  <text x="15" y="31.5" fill="#ffffff" font-family="'Roboto', sans-serif" font-weight="900" font-size="14" text-anchor="middle">T</text>
</svg>`;

const ICONS = {
    // Top Android & Cloud Ecosystems (Official Multi-color & Vector Brand SVGs via Standard CDNs)
    google: brandLogo('https://api.iconify.design/logos:google-icon.svg', 'account_circle', 'Google', 'icon-google'),
    gmail: brandLogo('https://api.iconify.design/logos:google-gmail.svg', 'mail', 'Gmail', 'icon-gmail'),
    googledrive: brandLogo('https://api.iconify.design/logos:google-drive.svg', 'cloud', 'Google Drive', 'icon-googledrive'),
    googlemeet: brandLogo('https://api.iconify.design/logos:google-meet.svg', 'video_call', 'Google Meet', 'icon-googlemeet'),
    samsung: SAMSUNG_SVG,
    microsoft: brandLogo('https://api.iconify.design/logos:microsoft-icon.svg', 'domain', 'Microsoft', 'icon-microsoft'),
    outlook: OUTLOOK_SVG,
    teams: TEAMS_SVG,
    onedrive: brandLogo('https://cdn.jsdelivr.net/npm/simple-icons@v11/icons/microsoftonedrive.svg', 'cloud_queue', 'Microsoft OneDrive', 'icon-onedrive'),
    xiaomi: brandLogo('https://cdn.jsdelivr.net/npm/simple-icons@v11/icons/xiaomi.svg', 'devices_other', 'Xiaomi', 'icon-xiaomi'),
    huawei: brandLogo('https://cdn.jsdelivr.net/npm/simple-icons@v11/icons/huawei.svg', 'hub', 'Huawei', 'icon-huawei'),

    // Social & Messaging (Official Multi-color Brand Icons)
    whatsapp: brandLogo('https://api.iconify.design/logos:whatsapp-icon.svg', 'chat', 'WhatsApp', 'icon-whatsapp'),
    whatsappBusiness: brandLogo('https://api.iconify.design/logos:whatsapp-icon.svg', 'store', 'WhatsApp Business', 'icon-whatsapp'),
    telegram: brandLogo('https://api.iconify.design/logos:telegram.svg', 'send', 'Telegram', 'icon-telegram'),
    facebook: brandLogo('https://api.iconify.design/logos:facebook.svg', 'group', 'Facebook', 'icon-facebook'),
    messenger: brandLogo('https://api.iconify.design/logos:messenger.svg', 'chat_bubble', 'Messenger', 'icon-messenger'),
    instagram: brandLogo('https://api.iconify.design/logos:instagram-icon.svg', 'photo_camera', 'Instagram', 'icon-instagram'),
    tiktok: brandLogo('https://api.iconify.design/logos:tiktok-icon.svg', 'music_note', 'TikTok', 'icon-tiktok'),
    discord: brandLogo('https://api.iconify.design/logos:discord-icon.svg', 'forum', 'Discord', 'icon-discord'),
    twitter: brandLogo('https://cdn.jsdelivr.net/npm/simple-icons@v11/icons/x.svg', 'tag', 'X', 'icon-twitter'),
    signal: brandLogo('https://api.iconify.design/logos:signal.svg', 'lock', 'Signal', 'icon-signal'),
    snapchat: brandLogo('https://cdn.jsdelivr.net/npm/simple-icons@v11/icons/snapchat.svg', 'camera_alt', 'Snapchat', 'icon-snapchat'),
    viber: brandLogo('https://api.iconify.design/logos:viber.svg', 'phone_in_talk', 'Viber', 'icon-viber'),
    skype: brandLogo('https://api.iconify.design/logos:skype.svg', 'call', 'Skype', 'icon-skype'),
    linkedin: brandLogo('https://api.iconify.design/logos:linkedin-icon.svg', 'work', 'LinkedIn', 'icon-linkedin'),
    reddit: brandLogo('https://api.iconify.design/logos:reddit-icon.svg', 'forum', 'Reddit', 'icon-reddit'),
    pinterest: brandLogo('https://api.iconify.design/logos:pinterest.svg', 'push_pin', 'Pinterest', 'icon-pinterest'),
    twitch: brandLogo('https://api.iconify.design/logos:twitch.svg', 'live_tv', 'Twitch', 'icon-twitch'),

    // Productivity, Utilities & Entertainment
    zoom: brandLogo('https://api.iconify.design/logos:zoom-icon.svg', 'videocam', 'Zoom', 'icon-zoom'),
    spotify: brandLogo('https://api.iconify.design/logos:spotify-icon.svg', 'headphones', 'Spotify', 'icon-spotify'),
    duolingo: brandLogo('https://api.iconify.design/logos:duolingo.svg', 'school', 'Duolingo', 'icon-duolingo'),
    dropbox: brandLogo('https://api.iconify.design/logos:dropbox.svg', 'folder_shared', 'Dropbox', 'icon-dropbox'),
    evernote: brandLogo('https://api.iconify.design/logos:evernote-icon.svg', 'note_alt', 'Evernote', 'icon-evernote'),
    bitwarden: brandLogo('https://api.iconify.design/logos:bitwarden-icon.svg', 'password', 'Bitwarden', 'icon-bitwarden'),
    onepassword: brandLogo('https://api.iconify.design/logos:1password-icon.svg', 'key', '1Password', 'icon-onepassword'),
    yahoo: brandLogo('https://api.iconify.design/logos:yahoo.svg', 'mail', 'Yahoo', 'icon-yahoo'),
    proton: brandLogo('https://cdn.jsdelivr.net/npm/simple-icons@v11/icons/protonmail.svg', 'mark_email_read', 'Proton', 'icon-proton'),
    amazon: brandLogo('https://api.iconify.design/logos:amazon-icon.svg', 'shopping_bag', 'Amazon', 'icon-amazon'),
    steam: brandLogo('https://api.iconify.design/logos:steam.svg', 'sports_esports', 'Steam', 'icon-steam'),
    strava: brandLogo('https://api.iconify.design/logos:strava.svg', 'directions_run', 'Strava', 'icon-strava'),
    netflix: brandLogo('https://api.iconify.design/logos:netflix-icon.svg', 'movie', 'Netflix', 'icon-netflix'),
    uber: brandLogo('https://api.iconify.design/logos:uber.svg', 'local_taxi', 'Uber', 'icon-uber'),
    waze: brandLogo('https://api.iconify.design/logos:waze-icon.svg', 'navigation', 'Waze', 'icon-waze'),
    paypal: brandLogo('https://api.iconify.design/logos:paypal.svg', 'payments', 'PayPal', 'icon-paypal'),

    // System & Organizational Accounts (Material 3 Icons)
    work: `<span class="material-symbols-rounded icon-work">badge</span>`,
    email: `<span class="material-symbols-rounded icon-email">mark_email_read</span>`,
    generic: `<span class="material-symbols-rounded icon-generic">account_circle</span>`
};

export function getAccountVisuals(type) {
    const t = (type || '').toLowerCase();

    // Google Ecosystem
    if (t.includes('google') || t.includes('gmail') || t.includes('tachyon') || t.includes('googlemeet') || t.includes('docs')) {
        if (t.includes('gmail') || t.endsWith('.gm')) {
            return { label: 'Gmail', brandName: 'דוא"ל Gmail', html: ICONS.gmail, class: 'acc-gmail', canBypass: true };
        }
        if (t.includes('tachyon') || t.includes('meet')) {
            return { label: 'Google Meet', brandName: 'Google Meet', html: ICONS.googlemeet, class: 'acc-google', canBypass: true };
        }
        if (t.includes('drive') || t.includes('docs')) {
            return { label: 'Google Drive', brandName: 'Google Drive', html: ICONS.googledrive, class: 'acc-google', canBypass: true };
        }
        return { label: 'Google', brandName: 'חשבון Google', html: ICONS.google, class: 'acc-google', canBypass: true };
    }

    // Samsung Ecosystem
    if (t.includes('samsung') || t.includes('osp')) {
        return { label: 'Samsung', brandName: 'חשבון Samsung', html: ICONS.samsung, class: 'acc-samsung', canBypass: true };
    }

    // Microsoft Ecosystem
    if (t.includes('microsoft') || t.includes('outlook') || t.includes('azure') || t.includes('skydrive') || t.includes('onedrive') || t.includes('teams') || t.includes('office')) {
        if (t.includes('outlook')) {
            return { label: 'Microsoft', brandName: 'דוא"ל Microsoft Outlook', html: ICONS.outlook, class: 'acc-microsoft', canBypass: true };
        }
        if (t.includes('teams')) {
            return { label: 'Teams', brandName: 'Microsoft Teams', html: ICONS.teams, class: 'acc-teams', canBypass: true };
        }
        if (t.includes('skydrive') || t.includes('onedrive')) {
            return { label: 'OneDrive', brandName: 'Microsoft OneDrive', html: ICONS.onedrive, class: 'acc-microsoft', canBypass: true };
        }
        return { label: 'Microsoft', brandName: 'חשבון Microsoft', html: ICONS.microsoft, class: 'acc-microsoft', canBypass: true };
    }

    // WhatsApp
    if (t.includes('whatsapp')) {
        const isBiz = t.includes('w4b') || t.includes('business');
        return { label: isBiz ? 'WhatsApp Business' : 'WhatsApp', brandName: isBiz ? 'חשבון WhatsApp Business' : 'חשבון WhatsApp', html: isBiz ? ICONS.whatsappBusiness : ICONS.whatsapp, class: 'acc-whatsapp', canBypass: true };
    }

    // Telegram
    if (t.includes('telegram') || t.includes('challegram')) {
        return { label: 'Telegram', brandName: 'חשבון Telegram', html: ICONS.telegram, class: 'acc-telegram', canBypass: true };
    }

    // Xiaomi / MIUI (requires manual sign-out to avoid Find Device lock)
    if (t.includes('xiaomi') || t.includes('miui')) {
        return { label: 'Xiaomi', brandName: 'חשבון Xiaomi Mi', html: ICONS.xiaomi, class: 'acc-xiaomi', canBypass: false };
    }

    // Meta / Facebook / Messenger
    if (t.includes('facebook') || t.includes('messenger') || t.includes('katana') || t.includes('orca') || t.includes('meta')) {
        if (t.includes('messenger') || t.includes('orca')) {
            return { label: 'Messenger', brandName: 'Facebook Messenger', html: ICONS.messenger, class: 'acc-messenger', canBypass: true };
        }
        return { label: 'Meta', brandName: 'חשבון Meta / Facebook', html: ICONS.facebook, class: 'acc-facebook', canBypass: true };
    }

    // Instagram
    if (t.includes('instagram')) {
        return { label: 'Instagram', brandName: 'חשבון Instagram', html: ICONS.instagram, class: 'acc-instagram', canBypass: true };
    }

    // TikTok
    if (t.includes('tiktok') || t.includes('musically')) {
        return { label: 'TikTok', brandName: 'חשבון TikTok', html: ICONS.tiktok, class: 'acc-tiktok', canBypass: true };
    }

    // Discord
    if (t.includes('discord')) {
        return { label: 'Discord', brandName: 'חשבון Discord', html: ICONS.discord, class: 'acc-discord', canBypass: true };
    }

    // Zoom
    if (t.includes('zoom') || t.includes('videomeetings')) {
        return { label: 'Zoom', brandName: 'חשבון Zoom', html: ICONS.zoom, class: 'acc-zoom', canBypass: true };
    }

    // Spotify
    if (t.includes('spotify')) {
        return { label: 'Spotify', brandName: 'חשבון Spotify', html: ICONS.spotify, class: 'acc-spotify', canBypass: true };
    }

    // Duolingo
    if (t.includes('duolingo')) {
        return { label: 'Duolingo', brandName: 'חשבון Duolingo', html: ICONS.duolingo, class: 'acc-duolingo', canBypass: true };
    }

    // X / Twitter
    if (t.includes('twitter') || t.includes('tweet') || t.includes('.x.') || t.endsWith('.x')) {
        return { label: 'X', brandName: 'חשבון X (Twitter)', html: ICONS.twitter, class: 'acc-twitter', canBypass: true };
    }

    // Huawei
    if (t.includes('huawei') || t.includes('hwid') || t.includes('hidisk')) {
        return { label: 'Huawei', brandName: 'חשבון Huawei ID', html: ICONS.huawei, class: 'acc-huawei', canBypass: true };
    }

    // Skype
    if (t.includes('skype')) {
        return { label: 'Skype', brandName: 'חשבון Skype', html: ICONS.skype, class: 'acc-skype', canBypass: true };
    }

    // Viber
    if (t.includes('viber')) {
        return { label: 'Viber', brandName: 'חשבון Viber', html: ICONS.viber, class: 'acc-viber', canBypass: true };
    }

    // Snapchat
    if (t.includes('snapchat')) {
        return { label: 'Snapchat', brandName: 'חשבון Snapchat', html: ICONS.snapchat, class: 'acc-snapchat', canBypass: true };
    }

    // Signal
    if (t.includes('signal') || t.includes('securesms')) {
        return { label: 'Signal', brandName: 'חשבון Signal', html: ICONS.signal, class: 'acc-signal', canBypass: true };
    }

    // LinkedIn
    if (t.includes('linkedin')) {
        return { label: 'LinkedIn', brandName: 'חשבון LinkedIn', html: ICONS.linkedin, class: 'acc-linkedin', canBypass: true };
    }

    // Dropbox
    if (t.includes('dropbox')) {
        return { label: 'Dropbox', brandName: 'חשבון Dropbox', html: ICONS.dropbox, class: 'acc-dropbox', canBypass: true };
    }

    // Evernote
    if (t.includes('evernote')) {
        return { label: 'Evernote', brandName: 'חשבון Evernote', html: ICONS.evernote, class: 'acc-evernote', canBypass: true };
    }

    // Reddit
    if (t.includes('reddit')) {
        return { label: 'Reddit', brandName: 'חשבון Reddit', html: ICONS.reddit, class: 'acc-reddit', canBypass: true };
    }

    // Amazon
    if (t.includes('amazon') || t.includes('kindle')) {
        return { label: 'Amazon', brandName: 'חשבון Amazon', html: ICONS.amazon, class: 'acc-amazon', canBypass: true };
    }

    // Password Managers
    if (t.includes('bitwarden')) {
        return { label: 'Bitwarden', brandName: 'חשבון Bitwarden', html: ICONS.bitwarden, class: 'acc-bitwarden', canBypass: true };
    }
    if (t.includes('1password') || t.includes('onepassword')) {
        return { label: '1Password', brandName: 'חשבון 1Password', html: ICONS.onepassword, class: 'acc-onepassword', canBypass: true };
    }

    // Yahoo & Proton Mail
    if (t.includes('yahoo')) {
        return { label: 'Yahoo', brandName: 'דוא"ל Yahoo', html: ICONS.yahoo, class: 'acc-yahoo', canBypass: true };
    }
    if (t.includes('proton') || t.includes('protonmail')) {
        return { label: 'Proton', brandName: 'חשבון Proton Mail', html: ICONS.proton, class: 'acc-proton', canBypass: true };
    }

    // Other Popular Apps
    if (t.includes('pinterest')) {
        return { label: 'Pinterest', brandName: 'חשבון Pinterest', html: ICONS.pinterest, class: 'acc-pinterest', canBypass: true };
    }
    if (t.includes('twitch')) {
        return { label: 'Twitch', brandName: 'חשבון Twitch', html: ICONS.twitch, class: 'acc-twitch', canBypass: true };
    }
    if (t.includes('steam')) {
        return { label: 'Steam', brandName: 'חשבון Steam', html: ICONS.steam, class: 'acc-steam', canBypass: true };
    }
    if (t.includes('strava')) {
        return { label: 'Strava', brandName: 'חשבון Strava', html: ICONS.strava, class: 'acc-strava', canBypass: true };
    }
    if (t.includes('netflix')) {
        return { label: 'Netflix', brandName: 'חשבון Netflix', html: ICONS.netflix, class: 'acc-netflix', canBypass: true };
    }
    if (t.includes('uber')) {
        return { label: 'Uber', brandName: 'חשבון Uber', html: ICONS.uber, class: 'acc-uber', canBypass: true };
    }
    if (t.includes('waze')) {
        return { label: 'Waze', brandName: 'חשבון Waze', html: ICONS.waze, class: 'acc-waze', canBypass: true };
    }
    if (t.includes('paypal')) {
        return { label: 'PayPal', brandName: 'חשבון PayPal', html: ICONS.paypal, class: 'acc-paypal', canBypass: true };
    }

    // Work Profile / Enterprise / MDM
    if (t.includes('work') || t.includes('knox') || t.includes('enterprise') || t.includes('mdm')) {
        return { label: 'Work Profile', brandName: 'פרופיל עבודה / ארגוני', html: ICONS.work, class: 'acc-work', canBypass: false };
    }

    // Generic Corporate Email / Exchange / POP3 / IMAP
    if (t.includes('mail') || t.includes('exchange') || t.includes('pop3') || t.includes('imap') || t.includes('email')) {
        return { label: 'Email', brandName: 'חשבון דוא"ל ארגוני (Exchange/IMAP)', html: ICONS.email, class: 'acc-exchange', canBypass: true };
    }

    const cleanType = type ? type.replace(/^com\./, '').split('.').slice(-2).join('.') : 'חשבון נוסף';
    return { label: cleanType, brandName: cleanType, html: ICONS.generic, class: 'acc-unknown', canBypass: true };
}

// --- Dynamic Parser Helpers ---

/**
 * Fetch account dump output from dumpsys account with integrity verification
 */
export async function getAccountDump() {
    let output = "";
    let attempts = 0;
    const maxAttempts = 2;

    while (attempts < maxAttempts) {
        attempts++;
        try {
            output = await executeAdbCommand("dumpsys account", "בדיקת חשבונות מעמיקה (dumpsys account)", true);
            
            const trimmed = (output || "").trim();
            const lower = trimmed.toLowerCase();

            // Validate that the output is not a known system error
            if (lower.includes("can't find service") || lower.includes("deadobjectexception") || lower.includes("service not found")) {
                throw new Error("שירות החשבונות באנדרואיד אינו זמין (ייתכן שהמכשיר נטען או נעול)");
            }

            // If output is completely empty on connected device, retry once
            if (!trimmed && attempts < maxAttempts) {
                await wait(600);
                continue;
            }

            return output;
        } catch (e) {
            console.warn(`dumpsys account query attempt ${attempts} error:`, e);
            if (attempts >= maxAttempts) {
                throw new Error(`שגיאה בקריאת חשבונות מהמכשיר: ${e.message || 'פלט ריק או שגיאת שירות'}`);
            }
            await wait(600);
        }
    }
    return output;
}

/**
 * Parse active account entries from ADB dumpsys output
 * Returns Array<{ name: string, type: string }>
 */
export function parseActiveAccounts(rawOutput) {
    const unique = new Map();
    if (!rawOutput) return [];

    // Pattern 1: Account {name=foo@gmail.com, type=com.google}
    const accountRegex = /Account\s*\{?\s*name[=:]\s*([^\s,]+)[^}]*?type[=:]\s*([^\s,}]+)/gi;
    for (const m of rawOutput.matchAll(accountRegex)) {
        if (m[1] && m[2]) {
            const name = m[1].trim();
            const type = m[2].trim();
            unique.set(`${name}|${type}`, { name, type });
        }
    }

    // Pattern 2: Generic fallback regex for lines like: name=user@test.com, type=com.google
    if (unique.size === 0) {
        const fallbackRegex = /name=([^\s,]+)[^}]*?type=([^\s}]+)/gi;
        for (const m of rawOutput.matchAll(fallbackRegex)) {
            if (m[1] && m[2]) {
                const name = m[1].trim();
                const type = m[2].trim();
                unique.set(`${name}|${type}`, { name, type });
            }
        }
    }

    return Array.from(unique.values());
}

/**
 * Extract type -> packageName mapping dynamically from dumpsys account
 */
export function parseAuthenticatorMapping(dumpsysOutput) {
    const map = new Map();
    if (!dumpsysOutput) return map;

    // Pattern 1: AuthenticatorDescription {type=com.google, packageName=com.google.android.gms, ...}
    const descRegex = /AuthenticatorDescription\s*\{\s*type=([^,\s]+),\s*packageName=([^,\s]+)/gi;
    for (const match of dumpsysOutput.matchAll(descRegex)) {
        if (match[1] && match[2]) {
            map.set(match[1].trim(), match[2].trim());
        }
    }

    // Pattern 2: ComponentInfo{com.pkg.name/...} ... type=com.pkg.type
    const serviceRegex = /ComponentInfo\{([^\/\}]+)\/[^\}]+\}[\s\S]{1,400}?type=([^\s,]+)/gi;
    for (const match of dumpsysOutput.matchAll(serviceRegex)) {
        if (match[1] && match[2]) {
            const pkg = match[1].trim();
            const type = match[2].trim();
            if (!map.has(type)) {
                map.set(type, pkg);
            }
        }
    }

    return map;
}

/**
 * Get Set of all installed packages on device
 */
export async function getInstalledPackages() {
    try {
        const res = await executeAdbShellRaw("pm list packages", "Get Installed Packages", true);
        return parsePackageListOutput(res.output);
    } catch (e) {
        console.warn("Failed to get installed packages:", e);
        return new Set();
    }
}

/**
 * Get Set of currently enabled packages for user 0
 */
export async function getEnabledPackages() {
    try {
        const res = await executeAdbShellRaw("pm list packages --user 0 -e", "Get Enabled Packages", true);
        return parsePackageListOutput(res.output);
    } catch (e) {
        console.warn("Failed to get enabled packages:", e);
        return new Set();
    }
}

/**
 * Discover all packages registering an android.accounts.AccountAuthenticator service
 */
export async function getAuthenticatorServicePackages() {
    try {
        const res = await executeAdbShellRaw(
            "cmd package query-services -a android.accounts.AccountAuthenticator 2>/dev/null || true",
            "Query AccountAuthenticator Services",
            true
        );
        return parseQueryServicesPackages(res.output);
    } catch (e) {
        console.warn("Failed to query AccountAuthenticator services:", e);
        return [];
    }
}

/**
 * List secondary users (Dual Messenger, Secure Folder, Work Profile, Private Space, etc.)
 */
export async function getSecondaryUsers() {
    try {
        const res = await executeAdbShellRaw("pm list users", "בדיקת משתמשים משניים", true);
        const parsed = parseUsersOutput(res.output);
        appState.secondaryUsers = parsed.secondaryUsers;
        return parsed.secondaryUsers;
    } catch (e) {
        console.warn("Failed to list users:", e);
        return [];
    }
}

/**
 * Remove a secondary user by numeric ID (> 0)
 */
export async function removeSecondaryUser(userId) {
    const id = parseInt(userId, 10);
    if (isNaN(id) || id <= 0) {
        return { ok: false, output: "מזהה משתמש לא תקין" };
    }
    const res = await executeAdbShellRaw(`pm remove-user ${id}`, `הסרת משתמש משני ${id}`, false, 20000);
    const low = (res.output || '').toLowerCase();
    const ok = low.includes('success') && !low.includes('error') && !low.includes('exception');
    return { ok, output: res.trimmed || '' };
}

// --- Live Account Polling State ---
let pollTimer = null;
let pollInFlight = false;
let pollAutoContinue = false;
let pollPaused = false;
let lastPollSignature = '';

function updateLivePollBar({ visible = false, active = false, text = '' } = {}) {
    const bar = document.getElementById('live-account-poll-bar');
    const textEl = document.getElementById('live-poll-status-text');
    const dotEl = document.getElementById('live-poll-dot');
    const btnEl = document.getElementById('btn-toggle-account-poll');

    if (bar) bar.style.display = visible ? 'flex' : 'none';
    if (textEl && text) textEl.textContent = text;
    if (dotEl) dotEl.classList.toggle('paused', !active);
    if (btnEl) {
        btnEl.innerHTML = active
            ? '<span class="material-symbols-rounded">pause</span> השהה מעקב'
            : '<span class="material-symbols-rounded">play_arrow</span> הפעל מעקב';
    }
}

export function stopAccountPolling() {
    if (pollTimer) {
        clearInterval(pollTimer);
        pollTimer = null;
    }
    pollInFlight = false;
    pollAutoContinue = false;
    pollPaused = false;
    lastPollSignature = '';
    updateLivePollBar({ visible: false, active: false });
}

export function startAccountPolling({ autoContinue = false } = {}) {
    if (!appState.adbConnected || !appState.adbInstance) return;
    if (autoContinue) {
        pollAutoContinue = true;
    }
    pollPaused = false;

    const intervalMs = CONFIG.ACCOUNT_POLL_INTERVAL_MS || 3000;
    const statusLabel = pollAutoContinue
        ? 'מעקב חי פעיל — ממשיך אוטומטית ברגע שכל החשבונות יוסרו'
        : 'מעקב חי פעיל — מתרענן אוטומטית כל 3 שניות';
    updateLivePollBar({ visible: true, active: true, text: statusLabel });

    if (pollTimer) return;

    pollTimer = setInterval(async () => {
        const accountsPage = document.getElementById('page-accounts');
        if (!accountsPage || !accountsPage.classList.contains('active')) {
            stopAccountPolling();
            return;
        }
        if (!appState.adbConnected || !appState.adbInstance || appState.isExecutingCommand || pollInFlight) {
            return;
        }

        pollInFlight = true;
        try {
            const [accRes, usrRes] = await Promise.all([
                executeAdbShellRaw("dumpsys account", "סריקת חשבונות ברקע", true, 8000),
                executeAdbShellRaw("pm list users", "סריקת משתמשים ברקע", true, 8000)
            ]);
            const accounts = parseActiveAccounts(accRes.output);
            const parsedUsers = parseUsersOutput(usrRes.output);
            const secondaryUsers = parsedUsers.secondaryUsers || [];
            const signature = [
                accounts.map(a => `${a.name}|${a.type}`).sort().join(','),
                secondaryUsers.map(u => `${u.id}|${u.name}`).sort().join(',')
            ].join('::');

            if (accounts.length === 0 && secondaryUsers.length === 0) {
                const shouldContinue = pollAutoContinue;
                stopAccountPolling();
                showToast("כל החשבונות הוסרו!", 'check_circle');
                log("מעקב חי: זוהה 0 חשבונות ו-0 משתמשים משניים!", 'success');
                await checkAccounts();
                if (shouldContinue && appState.adbConnected && appState.accountsClean) {
                    setTimeout(() => {
                        const page = document.getElementById('page-accounts');
                        if (page && page.classList.contains('active') && appState.adbConnected && appState.accountsClean) {
                            navigateTo('page-update', 3);
                        }
                    }, 1200);
                }
                return;
            }

            const countSummary = `נותרו ${accounts.length} חשבונות` +
                (secondaryUsers.length > 0 ? ` ו-${secondaryUsers.length} משתמשים משניים` : '') +
                (pollAutoContinue ? ' — ימשיך אוטומטית בהגעה ל-0' : '');
            updateLivePollBar({ visible: true, active: true, text: countSummary });

            if (lastPollSignature && signature !== lastPollSignature) {
                lastPollSignature = signature;
                await checkAccounts({ silentRefresh: true });
            } else if (!lastPollSignature) {
                lastPollSignature = signature;
            }
        } catch (err) {
            console.warn("Account live poll warning:", err);
        } finally {
            pollInFlight = false;
        }
    }, intervalMs);
}

export function toggleAccountPolling() {
    if (pollTimer && !pollPaused) {
        clearInterval(pollTimer);
        pollTimer = null;
        pollPaused = true;
        updateLivePollBar({ visible: true, active: false, text: 'המעקב החי מושהה — לחצו "הפעל מעקב" או "בדוק שוב"' });
    } else {
        startAccountPolling({ autoContinue: pollAutoContinue });
    }
}

/**
 * Open Android Account / Sync settings screen on the connected device
 * and automatically start live polling with auto-continue at 0 accounts.
 */
export async function openDeviceAccountSettings() {
    try {
        await executeAdbShellRaw("am start -a android.settings.SYNC_SETTINGS", "פתיחת הגדרות חשבונות", false, 10000);
        showToast("נפתח מסך החשבונות — מעקב חי הופעל!");
        log("נפתח מסך הגדרות החשבונות במכשיר. מעקב אוטומטי חי הופעל (ימשיך לבד ברגע שיגיעו ל-0 חשבונות).", 'info');
        startAccountPolling({ autoContinue: true });
    } catch (e) {
        showToast("לא ניתן לפתוח את הגדרות החשבונות");
    }
}

// --- On-device authgate snapshot helpers ---

export async function readDeviceSnapshot() {
    try {
        const res = await executeAdbShellRaw(
            `cat ${CONFIG.ON_DEVICE_SNAPSHOT_PATH} 2>/dev/null || true`,
            "קריאת קובץ שחזור במכשיר",
            true,
            8000
        );
        return (res.output || '')
            .split(/\r?\n/)
            .map(s => s.trim())
            .filter(p => VALID_PKG_RE.test(p));
    } catch (e) {
        console.warn("readDeviceSnapshot warning:", e);
        return [];
    }
}

export async function writeDeviceSnapshot(pkgs) {
    const safe = Array.from(new Set((pkgs || []).filter(p => typeof p === 'string' && VALID_PKG_RE.test(p))));
    if (safe.length === 0) {
        await removeDeviceSnapshot();
        return;
    }
    try {
        const args = safe.map(p => `'${p}'`).join(' ');
        await executeAdbShellRaw(
            `printf '%s\\n' ${args} > '${CONFIG.ON_DEVICE_SNAPSHOT_PATH}'`,
            "שמירת קובץ שחזור במכשיר",
            true,
            8000
        );
    } catch (e) {
        console.warn("writeDeviceSnapshot warning:", e);
    }
}

export async function removeDeviceSnapshot() {
    try {
        await executeAdbShellRaw(
            `rm -f '${CONFIG.ON_DEVICE_SNAPSHOT_PATH}'`,
            "ניקוי קובץ שחזור במכשיר",
            true,
            8000
        );
    } catch (e) {
        console.warn("removeDeviceSnapshot warning:", e);
    }
}

/**
 * Resolve the backing package for an account type using multi-tier strategies
 */
export function resolvePackageForAccount(accountType, authMap, installedPackages) {
    return resolvePackageForAccountType(accountType, authMap, installedPackages, ACCOUNT_PKG_MAP);
}

/**
 * Computes preview information for bypass modal using live query-services + dumpsys
 */
export async function getBypassPreview() {
    const rawDump = await getAccountDump();
    const activeAccounts = parseActiveAccounts(rawDump);
    const isSdk14 = (appState.sdkVersion || 0) >= 34;
    const isSdk16 = (appState.sdkVersion || 0) >= 36;
    const canSetupBypass = evaluateSetupStateCompatibility({
        sdkVersion: appState.sdkVersion,
        securityPatch: appState.securityPatch,
        manufacturer: appState.deviceManufacturer,
        compatConfig: appState.setupCompatConfig
    }).allowed;
    const isCvePatched = isCve202548633Patched(appState.sdkVersion, appState.securityPatch);
    const isXiaomiDevice = /xiaomi|redmi|poco/i.test(appState.deviceManufacturer || '');

    if (activeAccounts.length === 0) {
        return {
            accounts: [],
            packages: [],
            activeAccountPackages: [],
            unbypassableAccounts: [],
            unresolvedAccounts: [],
            hasXiaomiAccount: false,
            isXiaomiDevice,
            isSdk14,
            isSdk16,
            canSetupBypass,
            isCvePatched,
            isBlockedSdk14: false,
            isBlockedSdk16: false
        };
    }

    const [installedPackages, enabledPackages, queryServicePackages] = await Promise.all([
        getInstalledPackages(),
        getEnabledPackages(),
        getAuthenticatorServicePackages()
    ]);
    const authMap = parseAuthenticatorMapping(rawDump);

    const plan = buildBypassPlan({
        activeAccounts,
        authMap,
        queryServicePackages,
        enabledPackages,
        installedPackages,
        protectedPackages: PROTECTED_PACKAGES,
        accountPkgMap: ACCOUNT_PKG_MAP,
        knownOffenders: KNOWN_OFFENDERS,
        manufacturer: appState.deviceManufacturer
    });

    return {
        accounts: activeAccounts,
        packages: plan.packagesToDisable,
        activeAccountPackages: plan.activeAccountPackages,
        unbypassableAccounts: plan.unbypassableAccounts,
        unresolvedAccounts: plan.unresolvedAccounts,
        hasXiaomiAccount: plan.hasXiaomiAccount,
        isXiaomiDevice: plan.isXiaomiDevice,
        isSdk14,
        isSdk16,
        canSetupBypass,
        isCvePatched,
        isBlockedSdk14: false,
        isBlockedSdk16: false
    };
}

function getSecondaryUserLabel(user) {
    if (user.isDualMessenger) return 'Dual Messenger (Samsung)';
    if (user.isSecureFolder) return 'תיקייה מאובטחת / Knox';
    if (user.isWorkProfile) return 'פרופיל עבודה (Work Profile)';
    if (user.isPrivateSpace) return 'מרחב פרטי (Private Space)';
    return 'משתמש משני';
}

function renderSecondaryUsersBox(secondaryUsers) {
    const box = document.getElementById('secondary-users-box');
    if (!box) return;

    if (!secondaryUsers || secondaryUsers.length === 0) {
        box.style.display = 'none';
        box.innerHTML = '';
        return;
    }

    const rows = secondaryUsers.map(u => {
        const label = getSecondaryUserLabel(u);
        const nameText = u.name ? `${u.name} (${label})` : label;
        return `
            <div class="secondary-user-row">
                <div class="secondary-user-info">
                    <span class="material-symbols-rounded">group_off</span>
                    <div>
                        <strong>${escapeHtml(nameText)}</strong>
                        <span class="secondary-user-meta">מזהה משתמש: ${escapeHtml(String(u.id))}</span>
                    </div>
                </div>
                <button class="btn btn-tonal btn-sm" type="button" onclick="removeSecondaryUserPrompt(${u.id})">
                    <span class="material-symbols-rounded">delete</span> הסר משתמש
                </button>
            </div>
        `;
    }).join('');

    box.style.display = 'block';
    box.innerHTML = `
        <div class="secondary-users-card">
            <div class="secondary-users-header">
                <span class="material-symbols-rounded">warning</span>
                <div>
                    <strong>זוהו ${secondaryUsers.length === 1 ? 'משתמש משני 1' : `${secondaryUsers.length} משתמשים משניים`} במכשיר</strong>
                    <div class="secondary-users-sub">Android חוסמת הגדרת Device Owner כשקיימים משתמשים נוספים (Dual Messenger, תיקייה מאובטחת, פרופיל עבודה או מרחב פרטי). <strong>שימו לב: מחיקת משתמש משני מוחקת את הנתונים והצ'אטים שבתוך אותו פרופיל משני (המשתמש הראשי אינו נפגע).</strong></div>
                </div>
            </div>
            <div class="secondary-users-list">${rows}</div>
        </div>
    `;
}

// --- Public Operations ---

export async function checkAccounts({ silentRefresh = false } = {}) {
    if (!appState.adbConnected) return showToast("ADB לא מחובר");

    const listDiv = document.getElementById('account-list');
    const heroStatus = document.getElementById('account-hero-status');
    const heroTitle = document.getElementById('account-hero-title');
    const heroDesc = document.getElementById('account-hero-desc');
    const heroIcon = document.getElementById('account-hero-icon');
    const bypassBtn = document.getElementById('btn-bypass-trigger');
    const nextBtn = document.getElementById('btn-next-acc');
    const actionOptions = document.getElementById('account-action-options');
    const optBypassCard = document.getElementById('opt-bypass-card');
    const optManualCard = document.getElementById('opt-manual-card');
    const manualHeading = document.getElementById('manual-choice-heading');
    const aapmBox = document.getElementById('aapm-warning-box');

    if (aapmBox) {
        aapmBox.style.display = (appState.sdkVersion || 0) >= 36 ? 'flex' : 'none';
    }

    if (!silentRefresh) {
        updateStatusBadge('account-status', '<span class="spin-icon material-symbols-rounded">sync</span> בודק חשבונות...', '');
        if (heroStatus) heroStatus.className = 'account-hero-card checking';
        if (heroTitle) heroTitle.textContent = 'סורק חשבונות פעילים במכשיר...';
        if (heroDesc) heroDesc.textContent = 'מבצע בדיקת עומק של חשבונות המערכת דרך ADB';
        if (heroIcon) heroIcon.textContent = 'sync';

        if (actionOptions) actionOptions.style.display = 'none';
        if (bypassBtn) bypassBtn.style.display = 'none';
        if (listDiv) listDiv.innerHTML = '<div class="account-skeleton-loader"><div class="skeleton-row"></div><div class="skeleton-row"></div></div>';
    }

    try {
        await checkDeviceMdmAndPackageStatus();
        const [rawDump, secondaryUsers] = await Promise.all([
            getAccountDump(),
            appState.isLockSuiteDeviceOwner ? Promise.resolve([]) : getSecondaryUsers()
        ]);
        const accounts = parseActiveAccounts(rawDump);
        const sdk = appState.sdkVersion || 0;
        const canSetupBypass = evaluateSetupStateCompatibility({
            sdkVersion: sdk,
            securityPatch: appState.securityPatch,
            manufacturer: appState.deviceManufacturer,
            compatConfig: appState.setupCompatConfig
        }).allowed;
        const isCvePatched = isCve202548633Patched(sdk, appState.securityPatch);
        const isSdk14To15Unpatched = sdk >= 34 && !isCvePatched;
        const releaseLabel = appState.androidRelease || (sdk >= 37 ? '17' : (sdk >= 36 ? '16' : (sdk >= 34 ? '14/15' : '')));
        const isXiaomiDevice = /xiaomi|redmi|poco/i.test(appState.deviceManufacturer || '');

        renderSecondaryUsersBox(appState.isLockSuiteDeviceOwner ? [] : secondaryUsers);

        if (appState.isOtherMdmActive && appState.activeMdmPackage && appState.activeMdmPackage !== 'null') {
            stopAccountPolling();
            const safeMdm = escapeHtml(appState.activeMdmPackage || 'מנהל אחר');
            updateStatusBadge('account-status', '<span class="material-symbols-rounded">gpp_bad</span> קיים מנהל מכשיר', 'error');
            if (nextBtn) nextBtn.disabled = true;
            appState.accountsClean = false;

            if (heroStatus) heroStatus.className = 'account-hero-card error';
            if (heroTitle) heroTitle.textContent = `זוהה מנהל מכשיר (MDM) פעיל: ${appState.activeMdmPackage || 'מנהל אחר'}`;
            if (heroDesc) {
                heroDesc.innerHTML = `המכשיר כבר מנוהל על ידי אפליקציה או ארגון אחר (<strong>${safeMdm}</strong>).<br>מערכת Android חוסמת הגדרת מנהל נוסף. נדרש <strong>איפוס יצרן (Factory Reset)</strong>.`;
            }
            if (heroIcon) heroIcon.textContent = 'gpp_bad';
            if (actionOptions) actionOptions.style.display = 'none';

            if (listDiv) {
                listDiv.innerHTML = `
                    <div class="account-error-state" style="padding: 24px; text-align: center; background: var(--md-sys-color-surface-variant); border-radius: var(--border-radius-lg, 16px); margin-top: 10px;">
                        <div style="color: var(--md-sys-color-error, #F28B82); font-size: 1.1rem; font-weight: 700; margin-bottom: 8px;">
                            <span class="material-symbols-rounded" style="vertical-align: middle;">lock_clock</span> נדרש איפוס יצרן למכשיר
                        </div>
                        <div style="font-size: 0.9rem; color: var(--md-sys-color-on-surface-variant);">
                            קיים מנהל מכשיר (Device Owner) פעיל של <strong>${safeMdm}</strong>. לא ניתן להתקין מנהל מכשיר נוסף במקביל.
                        </div>
                    </div>
                `;
            }
            return;
        }

        if (!appState.isLockSuiteDeviceOwner && secondaryUsers.length > 0) {
            updateStatusBadge('account-status', `<span class="material-symbols-rounded">group_off</span> זוהו משתמשים משניים`, 'error');
            if (nextBtn) nextBtn.disabled = true;
            appState.accountsClean = false;

            if (heroStatus) heroStatus.className = 'account-hero-card error';
            if (heroTitle) heroTitle.textContent = secondaryUsers.length === 1 ? 'זוהה משתמש משני במכשיר' : `זוהו ${secondaryUsers.length} משתמשים משניים במכשיר`;
            if (heroDesc) {
                heroDesc.textContent = 'הסירו את המשתמשים המשניים למעלה (Dual Messenger / תיקייה מאובטחת / פרופיל עבודה) ולאחר מכן לחצו "בדוק שוב".';
            }
            if (heroIcon) heroIcon.textContent = 'group_off';
            if (actionOptions) actionOptions.style.display = 'none';
            if (listDiv) listDiv.innerHTML = '';
            return;
        }

        if (accounts.length === 0) {
            stopAccountPolling();
            updateStatusBadge('account-status', '<span class="material-symbols-rounded">check_circle</span> מכשיר נקי', 'success');
            if (nextBtn) nextBtn.disabled = false;
            appState.accountsClean = true;

            if (heroStatus) heroStatus.className = 'account-hero-card clean';
            if (appState.isLockSuiteDeviceOwner) {
                if (heroTitle) heroTitle.textContent = 'LockSuite כבר מוגדר כמנהל המכשיר';
                if (heroDesc) heroDesc.textContent = 'LockSuite מותקן ופעיל כ-Device Owner. מעבר לשלב הבא יאמת הרשאות ויפעיל את האפליקציה.';
            } else {
                if (heroTitle) heroTitle.textContent = 'המכשיר נקי מחשבונות';
                if (heroDesc) heroDesc.textContent = 'לא זוהו חשבונות חוסמים. ניתן להמשיך ישירות לשלב ההתקנה.';
            }
            if (heroIcon) heroIcon.textContent = 'verified_user';
            if (actionOptions) actionOptions.style.display = 'none';

            if (listDiv) {
                listDiv.innerHTML = `
                    <div class="account-clean-state">
                        <div class="clean-badge-icon">
                            <span class="material-symbols-rounded">check_circle</span>
                        </div>
                        <div class="clean-title">${appState.isLockSuiteDeviceOwner ? 'LockSuite מוגדר כ-Device Owner' : 'המכשיר נקי מחשבונות ומוכן להמשך'}</div>
                        <div class="clean-subtitle">${appState.isLockSuiteDeviceOwner ? 'LockSuite כבר מוגדר כמנהל המכשיר. ניתן להמשיך לשלב הבא.' : 'נקי מחשבונות - אין חשבונות פעילים שחוסמים את המשך ההתקנה.'}</div>
                    </div>
                `;
            }
        } else {
            const count = accounts.length;
            const countText = count === 1 ? 'חשבון 1' : `${count} חשבונות`;
            const visualsList = accounts.map(acc => getAccountVisuals(acc.type));
            const allUnbypassable = !canSetupBypass && visualsList.every(v => !v.canBypass);

            updateStatusBadge('account-status', `<span class="material-symbols-rounded">warning</span> נמצאו ${countText}`, 'error');
            appState.accountsClean = false;
            if (nextBtn) nextBtn.disabled = true;

            if (heroStatus) heroStatus.className = 'account-hero-card detected';
            if (heroTitle) heroTitle.textContent = count === 1 ? 'זוהה חשבון פעיל 1 במכשיר' : `זוהו ${count} חשבונות פעילים במכשיר`;
            if (heroDesc) {
                if (canSetupBypass) {
                    const verText = releaseLabel ? `Android ${releaseLabel}` : `SDK ${sdk}`;
                    const cveNote = isCvePatched && appState.securityPatch ? ` (אבטחה ${appState.securityPatch})` : '';
                    heroDesc.textContent = `${verText}${cveNote} זוהה: ניתן להפעיל את המצב המהיר ללא השבתת אפליקציות וללא אתחול, או להסיר ידנית בהגדרות עם מעקב אוטומטי חי.`;
                } else if (allUnbypassable) {
                    heroDesc.textContent = 'החשבונות שזוהו מחייבים הסרה ידנית בהגדרות המכשיר לפני ההתקנה.';
                } else {
                    heroDesc.textContent = 'הסר את החשבונות בהגדרות המכשיר (עם מעקב אוטומטי חי), או השתמש במצב עקיפה זמנית (Beta).';
                }
            }
            if (heroIcon) heroIcon.textContent = 'manage_accounts';

            // Configure Choice Cards (unified Setup-State bypass on Android 12–17; disable-user on <= 11)
            if (actionOptions) actionOptions.style.display = 'flex';
            if (optBypassCard) {
                optBypassCard.style.display = allUnbypassable ? 'none' : 'flex';
                const pillEl = optBypassCard.querySelector('.choice-pill-recommended');
                const descEl = optBypassCard.querySelector('.choice-desc');
                if (pillEl) {
                    if (canSetupBypass) {
                        pillEl.textContent = `Android ${releaseLabel || '12+'} — מהיר ללא אתחול`;
                    } else {
                        pillEl.textContent = 'מומלץ (Beta)';
                    }
                }
                if (descEl) {
                    if (canSetupBypass && isSdk14To15Unpatched) {
                        descEl.textContent = 'מנסה תחילה הפעלה מהירה ללא מחיקה, ללא השבתת אפליקציות וללא אתחול (Setup-State). שומר גיבוי אוטומטי של השבתה/אתחול אם יידרש.';
                    } else if (canSetupBypass) {
                        descEl.textContent = 'מפעיל Device Owner במצב מהיר ללא מחיקת חשבונות, ללא השבתת אפליקציות וללא אתחול (Setup-State).';
                    } else {
                        descEl.textContent = 'השבתה זמנית של שירותי האימות בלחיצה אחת, ללא מחיקת נתונים, ושחזורם האוטומטי בסיום.';
                    }
                }
            }
            if (optManualCard) {
                if (!silentRefresh) {
                    optManualCard.open = allUnbypassable;
                }
                if (manualHeading) {
                    if (allUnbypassable) {
                        manualHeading.textContent = 'חובה להסיר חשבונות אלו ידנית בהגדרות המכשיר';
                    } else {
                        manualHeading.textContent = 'או הסרה ידנית בהגדרות המכשיר (עם מעקב חי אוטומטי)';
                    }
                }
            }

            if (bypassBtn) {
                bypassBtn.style.display = allUnbypassable ? 'none' : 'inline-flex';
                bypassBtn.classList.remove('btn-calm-info');
                bypassBtn.innerHTML = `<span class="material-symbols-rounded">bolt</span> הפעל עקיפה`;
            }

            let html = '';
            accounts.forEach((acc, idx) => {
                const vis = visualsList[idx];
                const isXiaomiAcc = (acc.type || '').toLowerCase().includes('xiaomi') || (acc.type || '').toLowerCase().includes('miui');
                let statusTag = '';
                if (canSetupBypass) {
                    if (isXiaomiAcc || isXiaomiDevice) {
                        statusTag = isXiaomiAcc
                            ? '<span class="acc-tag tag-bypassable">דורש \'הגדרות אבטחה\' ב-Xiaomi</span>'
                            : '<span class="acc-tag tag-bypassable">ניתן לעקיפה</span>';
                    } else {
                        statusTag = '<span class="acc-tag tag-bypassable">ניתן לעקיפה</span>';
                    }
                } else {
                    statusTag = !vis.canBypass
                        ? '<span class="acc-tag tag-manual">חובה להסיר ידנית</span>'
                        : '<span class="acc-tag tag-bypassable">ניתן לעקיפה</span>';
                }

                html += `
                    <div class="account-card ${vis.class}">
                        <div class="account-icon-wrapper">${vis.html}</div>
                        <div class="account-info">
                            <div class="account-header-line">
                                <span class="account-name" title="${escapeHtml(acc.name)}">${escapeHtml(acc.name)}</span>
                                ${statusTag}
                            </div>
                            <div class="account-type">
                                <span>${escapeHtml(vis.brandName)}</span>
                                <span class="type-pill">${escapeHtml(acc.type)}</span>
                            </div>
                        </div>
                    </div>
                `;
            });
            if (listDiv) listDiv.innerHTML = html;

            lastPollSignature = [
                accounts.map(a => `${a.name}|${a.type}`).sort().join(','),
                secondaryUsers.map(u => `${u.id}|${u.name}`).sort().join(',')
            ].join('::');

            if (!pollPaused && !silentRefresh) {
                startAccountPolling({ autoContinue: pollAutoContinue });
            }
        }
    } catch (e) {
        showToast("שגיאה בבדיקת החשבונות: " + (e.message || "תקלת תקשורת"));
        console.error(e);
        updateStatusBadge('account-status', '<span class="material-symbols-rounded">error</span> שגיאה בסריקה', 'error');
        if (nextBtn) nextBtn.disabled = true;
        appState.accountsClean = false;

        if (heroStatus) heroStatus.className = 'account-hero-card error';
        if (heroTitle) heroTitle.textContent = 'שגיאה בסריקת חשבונות המערכת';
        if (heroDesc) heroDesc.textContent = e.message || 'לא ניתן היה לאמת את החשבונות במכשיר. ודאו שהמכשיר דולק ואינו נעול, ולחצו "בדוק שוב".';
        if (heroIcon) heroIcon.textContent = 'error';

        if (listDiv) {
            listDiv.innerHTML = `
                <div class="account-error-state" style="padding: 24px; text-align: center; background: var(--md-sys-color-surface-variant); border-radius: var(--border-radius-lg, 16px); margin-top: 10px;">
                    <div style="color: var(--md-sys-color-error, #F28B82); font-size: 1.1rem; font-weight: 700; margin-bottom: 8px;">
                        <span class="material-symbols-rounded" style="vertical-align: middle;">warning</span> נכשלה קריאת רשימת החשבונות
                    </div>
                    <div style="font-size: 0.9rem; color: var(--md-sys-color-on-surface-variant); margin-bottom: 16px;">
                        ${escapeHtml(e.message || 'חלה שגיאה בתקשורת ADB עם שירות החשבונות של המכשיר.')}
                    </div>
                    <button class="btn btn-tonal" onclick="checkAccounts()">
                        <span class="material-symbols-rounded">refresh</span> נסה לסרוק שוב
                    </button>
                </div>
            `;
        }
    }
}

/**
 * Temporarily disable all eligible authenticator packages for user 0 (preserves all user data).
 * Records disabled packages in BOTH localStorage and on-device snapshot file.
 * Detects OEM SecurityException / protected rejections in appState.skippedDisablePackages.
 */
export async function disableAuthenticatorsForInstall(onProgress = null) {
    if (!appState.adbConnected || !appState.adbInstance) {
        throw new Error("ADB לא מחובר. יש לחבר את המכשיר מחדש.");
    }

    const rawDump = await getAccountDump();
    const activeAccounts = parseActiveAccounts(rawDump);
    const [installedPackages, enabledPackages, queryServicePackages] = await Promise.all([
        getInstalledPackages(),
        getEnabledPackages(),
        getAuthenticatorServicePackages()
    ]);
    const authMap = parseAuthenticatorMapping(rawDump);

    const plan = buildBypassPlan({
        activeAccounts,
        authMap,
        queryServicePackages,
        enabledPackages,
        installedPackages,
        protectedPackages: PROTECTED_PACKAGES,
        accountPkgMap: ACCOUNT_PKG_MAP,
        knownOffenders: KNOWN_OFFENDERS,
        manufacturer: appState.deviceManufacturer
    });

    appState.skippedDisablePackages = [];
    const disabled = [];
    const skipped = [];
    const pkgList = plan.packagesToDisable;

    for (let i = 0; i < pkgList.length; i++) {
        const pkg = pkgList[i];
        if (!VALID_PKG_RE.test(pkg)) continue;
        if (onProgress) onProgress(i + 1, pkgList.length, pkg);

        try {
            const res = await executeAdbShellRaw(
                `pm disable-user --user 0 ${pkg}`,
                `השבתת ${pkg}`,
                true,
                12000
            );
            const low = (res.output || '').toLowerCase();
            const failed = low.includes('securityexception') || low.includes('exception') || low.startsWith('error:') || low.includes('\nerror:');
            const ok = !failed && (low.includes('disabled') || low.includes('new state'));

            if (ok) {
                disabled.push(pkg);
                if (!appState.disabledPackages.includes(pkg)) {
                    appState.disabledPackages.push(pkg);
                }
                saveSessionState();
                await writeDeviceSnapshot(appState.disabledPackages);
                log(`הושבת זמנית: ${pkg}`, 'info');
            } else {
                skipped.push(pkg);
                appState.skippedDisablePackages.push(pkg);
                log(`המערכת חסמה השבתת ${pkg}: ${res.trimmed || 'לא נתמך'}`, 'warn');
            }
        } catch (err) {
            skipped.push(pkg);
            appState.skippedDisablePackages.push(pkg);
            log(`שגיאה בהשבתת ${pkg}: ${err.message || err}`, 'warn');
        }
        await wait(150);
    }

    return { plan, disabled, skipped };
}

/**
 * Arms bypass mode and transitions to installation where the 3-level cascade runs
 * AFTER the APK is already installed (avoiding premature disabling).
 */
export async function runAccountBypass() {
    if (!appState.adbConnected) return;

    stopAccountPolling();

    const warnBox = document.getElementById('bypass-warning');
    if (warnBox) warnBox.style.display = 'none';

    appState.bypassMode = true;
    appState.accountsClean = true;
    const msg = canUseSetupStateBypass(appState.sdkVersion)
        ? "מצב עקיפה מהיר (Android 12–17 Setup-State) הופעל. ההתקנה תתחיל מיד ללא השבתת אפליקציות וללא אתחול."
        : "מצב התקנה ללא הסרת חשבונות הופעל. ההתקנה תתחיל מיד (השבתה זמנית תתבצע רק לאחר התקנת ה-APK במידת הצורך).";
    log(msg, 'info');
    navigateTo('page-update', 3);
}

/**
 * Re-enable every package saved in appState, localStorage, and on-device snapshot.
 * Verifies each package is no longer disabled for user 0 before clearing recovery state.
 */
export async function restoreAccounts(silent = false) {
    if (!appState.adbConnected || !appState.adbInstance) {
        return { restored: [], failed: [...(appState.disabledPackages || [])] };
    }

    const beforeLocal = [...(appState.disabledPackages || [])];
    restoreSessionState();
    const deviceSnap = await readDeviceSnapshot();

    const combinedSet = new Set([
        ...beforeLocal,
        ...(appState.disabledPackages || []),
        ...deviceSnap
    ]);
    const pkgs = Array.from(combinedSet).filter(pkg => typeof pkg === 'string' && VALID_PKG_RE.test(pkg));

    if (pkgs.length === 0) {
        await removeDeviceSnapshot();
        clearSessionState();
        if (typeof window !== 'undefined' && window.updateRescueBanner) window.updateRescueBanner();
        return { restored: [], failed: [] };
    }

    if (!silent) log(`משחזר ${pkgs.length} רכיבי מערכת שהושבתו זמנית...`, 'info');

    for (const pkg of pkgs) {
        try {
            await executeAdbShellRaw(`pm enable --user 0 ${pkg}`, `Restore ${pkg}`, silent, 12000);
        } catch (e) {
            console.warn(`Failed to re-enable ${pkg} (--user 0):`, e);
        }
    }

    // Verify disabled list for user 0
    let disabledNow = new Set();
    try {
        const dRes = await executeAdbShellRaw("pm list packages --user 0 -d", "אימות שחזור רכיבים", true, 12000);
        disabledNow = parsePackageListOutput(dRes.output);
    } catch (e) {
        console.warn("Could not verify disabled packages list:", e);
    }

    const restored = [];
    const failed = [];

    for (const pkg of pkgs) {
        if (disabledNow.has(pkg)) {
            // Retry with fallback syntax without --user 0
            try {
                await executeAdbShellRaw(`pm enable ${pkg}`, `Retry Restore ${pkg}`, silent, 12000);
            } catch (e) {
                console.warn(`Retry pm enable ${pkg} failed:`, e);
            }
        }
    }

    // Re-check once after retries
    try {
        const dRes2 = await executeAdbShellRaw("pm list packages --user 0 -d", "אימות סופי של שחזור רכיבים", true, 12000);
        disabledNow = parsePackageListOutput(dRes2.output);
    } catch (e) {
        console.warn("Second disabled check failed:", e);
    }

    for (const pkg of pkgs) {
        if (disabledNow.has(pkg)) {
            failed.push(pkg);
        } else {
            restored.push(pkg);
        }
    }

    if (failed.length === 0) {
        await removeDeviceSnapshot();
        appState.disabledPackages = [];
        saveSessionState();
        if (!silent) log(`כל ${restored.length} הרכיבים שוחזרו ואומתו בהצלחה.`, 'success');
    } else {
        appState.disabledPackages = failed;
        saveSessionState();
        await writeDeviceSnapshot(failed);
        if (!silent) log(`אזהרה: ${failed.length} רכיבים עדיין מושבתים (${failed.join(', ')}). לחצו "שחזר רכיבים כעת".`, 'warn');
    }

    if (typeof window !== 'undefined' && window.updateRescueBanner) window.updateRescueBanner();
    return { restored, failed };
}