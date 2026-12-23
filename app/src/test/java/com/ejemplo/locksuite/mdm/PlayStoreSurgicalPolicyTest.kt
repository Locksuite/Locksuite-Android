package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy.NodeSnapshot
import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy.Phase
import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy.ScreenDecision
import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy.ScreenSnapshot
import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Critic-team test suite for the overlay-free Google Play listing guard (B.164).
 * Covers classic Views, Compose v53+ (no viewIds, merged multi-line nodes), screen sizes
 * (2.8" CAT S22 Flip, 6.7" tall phone, tablet, landscape), RTL Hebrew, scroll-past-header
 * traps (sticky collapsing toolbar, developer-only, body sections, review spoofing),
 * false-positive guards, false-negative/evasion defenses, and DNS session media hosts.
 */
class PlayStoreSurgicalPolicyTest {

    // ── Helper builders ──────────────────────────────────────────────────────────────────────

    private fun dp(v: Float, d: Float): Int = (v * d).toInt()

    private fun node(
        text: String = "",
        desc: String = "",
        cls: String = "android.widget.TextView",
        id: String = "",
        leftDp: Float = 16f,
        topDp: Float = 100f,
        rightDp: Float = 320f,
        bottomDp: Float = 128f,
        d: Float = 3f,
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false
    ) = NodeSnapshot(
        text = text,
        contentDescription = desc,
        className = cls,
        viewId = id,
        left = dp(leftDp, d),
        top = dp(topDp, d),
        right = dp(rightDp, d),
        bottom = dp(bottomDp, d),
        isClickable = clickable,
        isEditable = editable,
        isScrollable = scrollable
    )

    private fun toolbarNodes(d: Float = 3f, statusDp: Float = 28f, stickyTitle: String? = null, subpageTitle: String? = null): List<NodeSnapshot> {
        val list = ArrayList<NodeSnapshot>()
        val top = statusDp + 6f
        val bot = top + 44f
        list.add(node(desc = "Navigate up", cls = "android.widget.ImageButton", leftDp = 4f, topDp = top, rightDp = 52f, bottomDp = bot, d = d, clickable = true))
        list.add(node(desc = "Search", cls = "android.widget.ImageButton", leftDp = 260f, topDp = top, rightDp = 308f, bottomDp = bot, d = d, clickable = true))
        list.add(node(desc = "More options", cls = "android.widget.ImageButton", leftDp = 308f, topDp = top, rightDp = 356f, bottomDp = bot, d = d, clickable = true))
        val barTitle = stickyTitle ?: subpageTitle
        if (barTitle != null) {
            list.add(node(text = barTitle, leftDp = 64f, topDp = top + 8f, rightDp = 240f, bottomDp = bot - 8f, d = d))
        }
        return list
    }

    private fun standardScreen(
        nodes: List<NodeSnapshot>,
        pkg: String = PlayStoreSurgicalPolicy.PKG_PLAY_STORE,
        widthDp: Float = 360f,
        heightDp: Float = 800f,
        windowHeightDp: Float = heightDp,
        d: Float = 3f,
        statusDp: Float = 28f,
        split: Boolean = false,
        backing: Boolean = false,
        fromScroll: Boolean = false
    ) = ScreenSnapshot(
        packageName = pkg,
        windowLeft = 0,
        windowTop = 0,
        windowRight = dp(widthDp, d),
        windowBottom = dp(windowHeightDp, d),
        screenWidthPx = dp(widthDp, d),
        screenHeightPx = dp(heightDp, d),
        density = d,
        statusBarHeightPx = dp(statusDp, d),
        nodes = nodes,
        hasOtherAppSplitWindow = split,
        hasBackingListingWindow = backing,
        fromScrollEvent = fromScroll
    )

    private fun listingNodes(
        title: String,
        developer: String = "WhatsApp LLC",
        actionText: String = "Install",
        titleTopDp: Float = 104f,
        titleId: String = "",
        d: Float = 3f,
        statusDp: Float = 28f,
        stickyTitle: String? = null,
        extraNodes: List<NodeSnapshot> = emptyList()
    ): List<NodeSnapshot> {
        val list = ArrayList<NodeSnapshot>()
        list.addAll(toolbarNodes(d = d, statusDp = statusDp, stickyTitle = stickyTitle))
        list.add(node(text = title, id = titleId, leftDp = 96f, topDp = titleTopDp, rightDp = 340f, bottomDp = titleTopDp + 30f, d = d))
        list.add(node(text = developer, leftDp = 96f, topDp = titleTopDp + 34f, rightDp = 260f, bottomDp = titleTopDp + 54f, d = d))
        list.add(node(text = "Contains ads", leftDp = 96f, topDp = titleTopDp + 56f, rightDp = 200f, bottomDp = titleTopDp + 72f, d = d))
        list.add(node(text = "4.5★", leftDp = 24f, topDp = titleTopDp + 90f, rightDp = 90f, bottomDp = titleTopDp + 114f, d = d))
        list.add(node(text = "50 MB", leftDp = 120f, topDp = titleTopDp + 90f, rightDp = 180f, bottomDp = titleTopDp + 114f, d = d))
        list.add(node(text = "1B+", leftDp = 220f, topDp = titleTopDp + 90f, rightDp = 280f, bottomDp = titleTopDp + 114f, d = d))
        list.add(node(text = actionText, cls = "android.widget.Button", leftDp = 16f, topDp = titleTopDp + 130f, rightDp = 344f, bottomDp = titleTopDp + 174f, d = d, clickable = true))
        list.addAll(extraNodes)
        return list
    }

    private fun launchState(
        pkg: String = "com.whatsapp",
        label: String = "WhatsApp",
        elapsedMs: Long = 500L,
        prevTitle: String? = null,
        interacted: Boolean = false,
        promoAttempts: Int = 0
    ) = SessionState(
        targetPackage = pkg,
        knownAliases = PlayStoreSurgicalPolicy.buildKnownAliases(pkg, listOf(label)),
        phase = Phase.LAUNCHING,
        previousAnchoredTitle = prevTitle,
        elapsedSinceLaunchMs = elapsedMs,
        userInteractedBeforeAnchor = interacted,
        promoDismissAttempts = promoAttempts
    )

    private fun anchoredState(
        pkg: String = "com.whatsapp",
        label: String = "WhatsApp",
        anchoredTitle: String = "WhatsApp Messenger",
        anchoredDev: String? = "WhatsApp LLC",
        topDp: Float = 104f,
        widthDp: Float = 360f,
        d: Float = 3f,
        missingSinceMs: Long = 0L,
        nowMs: Long = 1000L
    ) = SessionState(
        targetPackage = pkg,
        knownAliases = PlayStoreSurgicalPolicy.buildKnownAliases(pkg, listOf(label)),
        phase = Phase.LISTING,
        anchoredTitle = anchoredTitle,
        anchoredDeveloper = anchoredDev,
        anchoredHeaderTopPx = dp(topDp, d),
        anchoredHeaderBottomPx = dp(topDp + 30f, d),
        anchoredWindowWidthPx = dp(widthDp, d),
        missingHeaderSinceMs = missingSinceMs,
        nowMs = nowMs
    )

    // ── 1. Classic View, Compose v53+, Multi-Screen & RTL Fixtures ───────────────────────────

    @Test
    fun classicViewListingAnchorsAndAllows() {
        val screen = standardScreen(listingNodes("WhatsApp Messenger", titleId = "com.android.vending:id/0_resource_name_obfuscated_title"))
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState())
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
        assertEquals("WhatsApp Messenger", res.observedTitle)
    }

    @Test
    fun composeListingWithoutAnyViewIdAnchorsProperly() {
        val screen = standardScreen(listingNodes("WhatsApp Messenger", titleId = ""))
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState())
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
        assertEquals("WhatsApp Messenger", res.observedTitle)
        assertEquals("WhatsApp LLC", res.observedDeveloper)
    }

    @Test
    fun catS22FlipSmallScreenAnchorsCleanly() {
        val d = 1.5f // 480x640 -> 320x426dp
        val screen = standardScreen(
            listingNodes("Waze", developer = "Waze", titleTopDp = 96f, d = d, statusDp = 24f),
            widthDp = 320f, heightDp = 426f, d = d, statusDp = 24f
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState("com.waze", "Waze"))
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
    }

    @Test
    fun tallPhoneWithPunchHoleStatusBarAnchorsCleanly() {
        val d = 2.625f
        val screen = standardScreen(
            listingNodes("Waze Navigation & Live Traffic", developer = "Waze", titleTopDp = 120f, d = d, statusDp = 48f),
            widthDp = 411f, heightDp = 914f, d = d, statusDp = 48f
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState("com.waze", "Waze"))
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
    }

    @Test
    fun landscapeRotationAllowsAnchoredTitleAtNewPosition() {
        val screen = standardScreen(
            listingNodes("WhatsApp Messenger", titleTopDp = 88f, d = 3f, statusDp = 20f),
            widthDp = 800f, heightDp = 360f, d = 3f, statusDp = 20f
        )
        val st = anchoredState(widthDp = 360f, topDp = 104f)
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, st)
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
    }

    @Test
    fun tabletListingAnchorsCleanly() {
        val screen = standardScreen(
            listingNodes("Telegram", developer = "Telegram FZ-LLC", titleTopDp = 110f, d = 2f, statusDp = 24f),
            widthDp = 800f, heightDp = 1280f, d = 2f, statusDp = 24f
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState("org.telegram.messenger", "Telegram"))
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
    }

    @Test
    fun hebrewRtlListingAnchorsCleanly() {
        val d = 3f
        val nodes = listOf(
            node(desc = "חזרה", cls = "android.widget.ImageButton", leftDp = 308f, topDp = 34f, rightDp = 356f, bottomDp = 78f, d = d, clickable = true),
            node(desc = "חיפוש", cls = "android.widget.ImageButton", leftDp = 52f, topDp = 34f, rightDp = 100f, bottomDp = 78f, d = d, clickable = true),
            node(desc = "עוד אפשרויות", cls = "android.widget.ImageButton", leftDp = 4f, topDp = 34f, rightDp = 52f, bottomDp = 78f, d = d, clickable = true),
            node(text = "וואטסאפ", leftDp = 60f, topDp = 104f, rightDp = 280f, bottomDp = 136f, d = d),
            node(text = "WhatsApp LLC", leftDp = 60f, topDp = 140f, rightDp = 280f, bottomDp = 160f, d = d),
            node(text = "התקנה", cls = "android.widget.Button", leftDp = 16f, topDp = 210f, rightDp = 344f, bottomDp = 254f, d = d, clickable = true)
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes, d = d), launchState("com.whatsapp", "WhatsApp"))
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
    }

    @Test
    fun heroBannerListingAllowsTitleLowerDown() {
        val screen = standardScreen(listingNodes("Waze", developer = "Waze", titleTopDp = 240f))
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState("com.waze", "Waze"))
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
    }

    @Test
    fun alreadyInstalledAppWithOpenAndUninstallIsAllowed() {
        val screen = standardScreen(
            listingNodes(
                "WhatsApp Messenger",
                actionText = "Open",
                extraNodes = listOf(node(text = "Uninstall", cls = "android.widget.Button", leftDp = 16f, topDp = 234f, rightDp = 170f, bottomDp = 278f, clickable = true))
            )
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState())
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
    }

    @Test
    fun activeDownloadReportsProgressAndStaysAllowed() {
        val screen = standardScreen(
            listingNodes(
                "WhatsApp Messenger",
                actionText = "Cancel",
                extraNodes = listOf(
                    node(text = "Downloading 42%", leftDp = 96f, topDp = 180f, rightDp = 280f, bottomDp = 200f),
                    node(text = "42%", leftDp = 280f, topDp = 180f, rightDp = 340f, bottomDp = 200f)
                )
            )
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, anchoredState())
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.hasDownloadProgress)
        assertEquals(42, res.detectedProgressPct)
    }

    @Test
    fun inlineRelatedSectionFarBelowHeaderDoesNotTriggerFalsePositive() {
        val screen = standardScreen(
            listingNodes(
                "WhatsApp Messenger",
                extraNodes = listOf(node(text = "Related to this app", topDp = 620f, bottomDp = 648f))
            )
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, anchoredState())
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
    }

    // ── 2. Scroll-Down Detection & Collapsing Toolbar Traps ──────────────────────────────────

    @Test
    fun minorScrollKeepingTitleBelowToolbarIsAllowed() {
        val screen = standardScreen(listingNodes("WhatsApp Messenger", titleTopDp = 92f), fromScroll = true)
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, anchoredState(topDp = 104f))
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
    }

    @Test
    fun heroBannerScrollMovingTitleUpButStillBelowToolbarIsAllowed() {
        val screen = standardScreen(listingNodes("Waze", developer = "Waze", titleTopDp = 100f), fromScroll = true)
        val st = anchoredState(pkg = "com.waze", label = "Waze", anchoredTitle = "Waze", anchoredDev = "Waze", topDp = 240f)
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, st)
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
    }

    @Test
    fun scrollingUntilTitleDisappearsOnScrollEventExitsImmediately() {
        val nodes = toolbarNodes() + listOf(
            node(text = "4.5★", topDp = 110f, bottomDp = 132f),
            node(text = "Install", cls = "android.widget.Button", topDp = 160f, bottomDp = 204f, clickable = true)
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes, fromScroll = true), anchoredState())
        assertEquals(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, res.decision)
    }

    @Test
    fun stickyCollapsedToolbarTrapExitsImmediately() {
        val nodes = toolbarNodes(stickyTitle = "WhatsApp Messenger") + listOf(
            node(text = "About this app", topDp = 160f, bottomDp = 188f),
            node(text = "Send messages and make free calls", topDp = 200f, bottomDp = 230f)
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes), anchoredState())
        assertEquals(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, res.decision)
        assertTrue(res.reason.startsWith("sticky_collapsed_toolbar"))
    }

    @Test
    fun stickyCollapsedToolbarWithDifferentAppExitsWrongApp() {
        val nodes = toolbarNodes(stickyTitle = "Candy Crush Saga") + listOf(
            node(text = "Install", cls = "android.widget.Button", topDp = 160f, bottomDp = 204f, clickable = true)
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes), anchoredState())
        assertEquals(ScreenDecision.EXIT_WRONG_APP, res.decision)
    }

    @Test
    fun developerOnlyRemainingAtTopExitsScrolledPastHeader() {
        val nodes = toolbarNodes() + listOf(
            node(text = "WhatsApp LLC", topDp = 92f, bottomDp = 114f),
            node(text = "Contains ads", topDp = 120f, bottomDp = 138f),
            node(text = "Install", cls = "android.widget.Button", topDp = 160f, bottomDp = 204f, clickable = true)
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes), anchoredState())
        assertEquals(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, res.decision)
        assertEquals("developer_only_at_top", res.reason)
    }

    @Test
    fun bodySectionAtTopExitsScrolledPastHeader() {
        for (hdr in listOf("About this app", "Similar apps", "Seguridad de los datos")) {
            val nodes = toolbarNodes() + listOf(
                node(text = hdr, topDp = 100f, bottomDp = 128f),
                node(text = "Details about the app go here", topDp = 140f, bottomDp = 168f)
            )
            val res = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes), anchoredState())
            assertEquals("Expected exit for $hdr", ScreenDecision.EXIT_SCROLLED_PAST_HEADER, res.decision)
        }
    }

    @Test
    fun mergedMultilineComposeNodePartiallyScrolledExits() {
        // Line 0 ("WhatsApp") is at top 40..66dp (above toolbarBottom 78dp); only "Contains ads" is below!
        val nodes = toolbarNodes() + listOf(
            node(
                text = "WhatsApp\nWhatsApp LLC\nContains ads",
                topDp = 40f,
                bottomDp = 118f
            ),
            node(text = "Install", cls = "android.widget.Button", topDp = 150f, bottomDp = 194f, clickable = true)
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes), anchoredState(anchoredTitle = "WhatsApp"))
        assertEquals(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, res.decision)
    }

    @Test
    fun spoofingAppNameInsideReviewBelowFoldStillExits() {
        val nodes = toolbarNodes() + listOf(
            node(text = "Waze", topDp = 420f, bottomDp = 446f), // Review far below anchored top 104dp
            node(text = "Great navigation app!", topDp = 450f, bottomDp = 474f)
        )
        val st = anchoredState(pkg = "com.waze", label = "Waze", anchoredTitle = "Waze", anchoredDev = "Waze", topDp = 104f)
        val res = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes, fromScroll = true), st)
        assertEquals(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, res.decision)
    }

    @Test
    fun singleEmptyFrameHysteresisWaitsThenExitsAfter400ms() {
        val nodes = toolbarNodes() + listOf(node(text = "4.5★", topDp = 150f, bottomDp = 172f))
        val first = PlayStoreSurgicalPolicy.evaluateScreen(
            standardScreen(nodes, fromScroll = false),
            anchoredState(missingSinceMs = 0L, nowMs = 1000L)
        )
        assertEquals(ScreenDecision.WAIT_LOADING, first.decision)

        val second = PlayStoreSurgicalPolicy.evaluateScreen(
            standardScreen(nodes, fromScroll = false),
            anchoredState(missingSinceMs = 1000L, nowMs = 1450L)
        )
        assertEquals(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, second.decision)
        assertEquals("header_missing_sustained", second.reason)
    }

    // ── 3. Zero False Positives (Localized Apps, Dialogs, Errors, Promos, Auth) ──────────────

    @Test
    fun localizedSynonymsMatchKnownAliases() {
        val adm = PlayStoreSurgicalPolicy.buildKnownAliases("com.google.android.apps.adm", listOf("Localizador"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Encontrar mi dispositivo", adm))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Google Find Hub", adm))

        val translate = PlayStoreSurgicalPolicy.buildKnownAliases("com.google.android.apps.translate", listOf("Traductor"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Google Translate", translate))

        val tefilon = PlayStoreSurgicalPolicy.buildKnownAliases("com.kosher.tefilon", listOf("Tefilon"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Tfilon", tefilon))

        val clima = PlayStoreSurgicalPolicy.buildKnownAliases("com.kosher.clima", listOf("Clima"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("מרכז המידע", clima))

        val wa = PlayStoreSurgicalPolicy.buildKnownAliases("com.whatsapp", listOf("WhatsApp"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("וואטסאפ", wa))

        val bw = PlayStoreSurgicalPolicy.buildKnownAliases("com.x8bit.bitwarden", listOf("Bitwarden"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Bitwarden Password Manager", bw))
    }

    @Test
    fun unknownLocalizedAppSettlesAndAnchorsThenRejectsSwitch() {
        val screen = standardScreen(listingNodes("Mi Banco Digital", developer = "Banco SA"))
        val stEarly = launchState("com.banco.app", "Bank App", elapsedMs = 800L)
        assertEquals(ScreenDecision.WAIT_LOADING, PlayStoreSurgicalPolicy.evaluateScreen(screen, stEarly).decision)

        val stReady = launchState("com.banco.app", "Bank App", elapsedMs = 1600L)
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, stReady)
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
        assertEquals("Mi Banco Digital", res.observedTitle)

        // Switching to another app after anchoring is rejected immediately
        val switched = standardScreen(listingNodes("Candy Crush Saga", developer = "King"))
        val stAnchored = anchoredState("com.banco.app", "Bank App", "Mi Banco Digital", "Banco SA")
        assertEquals(ScreenDecision.EXIT_WRONG_APP, PlayStoreSurgicalPolicy.evaluateScreen(switched, stAnchored).decision)
    }

    @Test
    fun verifiedByPlayProtectIsNeverTreatedAsEscape() {
        for (phrase in listOf("Verified by Play Protect", "Verificado por Play Protect", "מאומת על ידי Play Protect")) {
            val screen = standardScreen(
                listingNodes("WhatsApp Messenger", extraNodes = listOf(node(text = phrase, topDp = 310f, bottomDp = 330f)))
            )
            assertEquals(phrase, ScreenDecision.ALLOW_LISTING, PlayStoreSurgicalPolicy.evaluateScreen(screen, anchoredState()).decision)
        }
    }

    @Test
    fun legitimateDialogsAreAllowed() {
        val wifi = standardScreen(
            toolbarNodes() + listOf(node(text = "Download over Wi-Fi only?"), node(text = "Download now", clickable = true))
        )
        assertEquals(ScreenDecision.ALLOW_DIALOG, PlayStoreSurgicalPolicy.evaluateScreen(wifi, anchoredState()).decision)

        val accountSetup = standardScreen(
            listOf(node(text = "Complete account setup"), node(text = "Skip", clickable = true))
        )
        assertEquals(ScreenDecision.ALLOW_DIALOG, PlayStoreSurgicalPolicy.evaluateScreen(accountSetup, anchoredState()).decision)

        val noSpace = standardScreen(
            listOf(node(text = "Not enough space"), node(text = "Free up space", clickable = true))
        )
        assertEquals(ScreenDecision.ALLOW_DIALOG, PlayStoreSurgicalPolicy.evaluateScreen(noSpace, anchoredState()).decision)

        val uninstallConfirm = standardScreen(
            listOf(node(text = "Uninstall this app?"), node(text = "Uninstall", clickable = true))
        )
        assertEquals(ScreenDecision.ALLOW_DIALOG, PlayStoreSurgicalPolicy.evaluateScreen(uninstallConfirm, anchoredState()).decision)

        val floatingDialog = standardScreen(
            listOf(node(text = "Confirm download"), node(text = "OK", clickable = true)),
            windowHeightDp = 320f,
            backing = true
        )
        assertEquals(ScreenDecision.ALLOW_DIALOG, PlayStoreSurgicalPolicy.evaluateScreen(floatingDialog, anchoredState()).decision)
    }

    @Test
    fun legitimateErrorScreensAndNotCompatibleWithHeader() {
        for (msg in listOf("Item not found", "No connection", "Something went wrong")) {
            val onlyErr = standardScreen(listOf(node(text = msg, topDp = 240f, bottomDp = 270f)))
            assertEquals(msg, ScreenDecision.ALLOW_ERROR_SCREEN, PlayStoreSurgicalPolicy.evaluateScreen(onlyErr, launchState()).decision)
        }
        val notCompat = standardScreen(
            listingNodes(
                "WhatsApp Messenger",
                actionText = "Uninstall",
                extraNodes = listOf(node(text = "Your device isn't compatible with this version", topDp = 290f, bottomDp = 320f))
            )
        )
        assertEquals(ScreenDecision.ALLOW_LISTING, PlayStoreSurgicalPolicy.evaluateScreen(notCompat, anchoredState()).decision)
    }

    @Test
    fun promoBottomSheetDismissesThenExitsAfterMaxAttempts() {
        val nodes = listOf(
            node(text = "Try Play Pass free", topDp = 500f, bottomDp = 530f),
            node(text = "No thanks", cls = "android.widget.Button", topDp = 620f, bottomDp = 660f, clickable = true)
        )
        val res1 = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes), launchState(promoAttempts = 0))
        assertEquals(ScreenDecision.PROMO_DISMISSABLE, res1.decision)
        assertNotNull(res1.dismissButtonText)

        val resMax = PlayStoreSurgicalPolicy.evaluateScreen(
            standardScreen(nodes),
            launchState(promoAttempts = PlayStoreSurgicalPolicy.MAX_PROMO_DISMISS_ATTEMPTS)
        )
        assertEquals(ScreenDecision.EXIT_ESCAPE, resMax.decision)
        assertEquals("promo_not_dismissed", resMax.reason)

        assertFalse(PlayStoreSurgicalPolicy.isPromoDismissButton("Cerrar hoja"))
        assertFalse(PlayStoreSurgicalPolicy.isPromoDismissButton("Close sheet"))
        assertTrue(PlayStoreSurgicalPolicy.isPromoDismissButton("לא תודה"))
        assertTrue(PlayStoreSurgicalPolicy.isPromoDismissButton("לא עכשיו"))
    }

    @Test
    fun authPassThroughAllowsSignInButBlocksGmsNonAuth() {
        val gmsSignIn = standardScreen(
            pkg = PlayStoreSurgicalPolicy.PKG_GMS,
            nodes = listOf(node(text = "Sign in to your Google Account"), node(text = "Enter your password", editable = true))
        )
        assertEquals(ScreenDecision.PASS_THROUGH_AUTH, PlayStoreSurgicalPolicy.evaluateScreen(gmsSignIn, launchState()).decision)

        val gmsHe = standardScreen(
            pkg = PlayStoreSurgicalPolicy.PKG_GMS,
            nodes = listOf(node(text = "התחבר לחשבון Google"), node(text = "הזן את הסיסמה"))
        )
        assertEquals(ScreenDecision.PASS_THROUGH_AUTH, PlayStoreSurgicalPolicy.evaluateScreen(gmsHe, launchState()).decision)

        val playSignIn = standardScreen(
            nodes = listOf(node(text = "Sign in"), node(text = "Sign in to find the latest Android apps"))
        )
        assertEquals(ScreenDecision.PASS_THROUGH_AUTH, PlayStoreSurgicalPolicy.evaluateScreen(playSignIn, launchState()).decision)

        val gmsMyActivity = standardScreen(
            pkg = PlayStoreSurgicalPolicy.PKG_GMS,
            nodes = listOf(node(text = "My Activity"), node(text = "Web & App Activity"))
        )
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(gmsMyActivity, launchState()).decision)
    }

    @Test
    fun shortOneAndTwoCharAppNamesMatchExactOnly() {
        for (shortName in listOf("X", "YPF", "BNA+")) {
            val aliases = PlayStoreSurgicalPolicy.buildKnownAliases("com.test.app", listOf(shortName))
            assertTrue("$shortName should match itself", PlayStoreSurgicalPolicy.matchesKnownAlias(shortName, aliases))
            assertFalse("$shortName must not match TikTok", PlayStoreSurgicalPolicy.matchesKnownAlias("TikTok", aliases))
            assertFalse("$shortName must not match Telegram", PlayStoreSurgicalPolicy.matchesKnownAlias("Telegram", aliases))
        }
    }

    @Test
    fun stalePreviousAppFlashWaitsThenExits() {
        val prevScreen = standardScreen(listingNodes("Telegram", developer = "Telegram FZ-LLC"))
        val waitRes = PlayStoreSurgicalPolicy.evaluateScreen(
            prevScreen,
            launchState("com.whatsapp", "WhatsApp", elapsedMs = 1800L, prevTitle = "Telegram")
        )
        assertEquals(ScreenDecision.WAIT_LOADING, waitRes.decision)

        val exitRes = PlayStoreSurgicalPolicy.evaluateScreen(
            prevScreen,
            launchState("com.whatsapp", "WhatsApp", elapsedMs = 4000L, prevTitle = "Telegram")
        )
        assertEquals(ScreenDecision.EXIT_WRONG_APP, exitRes.decision)
    }

    // ── 4. Zero False Negatives (Attacks, Clones, Escapes, Developer Page) ───────────────────

    @Test
    fun switchingToOtherAppIsRejectedImmediately() {
        for (other in listOf("Candy Crush Saga", "Telegram", "Roblox")) {
            val screen = standardScreen(listingNodes(other, developer = "Other Studio"))
            assertEquals(other, ScreenDecision.EXIT_WRONG_APP, PlayStoreSurgicalPolicy.evaluateScreen(screen, anchoredState()).decision)
        }
    }

    @Test
    fun stopwordTrapGoogleKeepDoesNotMatchGoogleChromeOrPhotos() {
        val keepAliases = PlayStoreSurgicalPolicy.buildKnownAliases("com.google.android.keep", listOf("Google Keep"))
        assertFalse(PlayStoreSurgicalPolicy.matchesKnownAlias("Google Chrome", keepAliases))
        assertFalse(PlayStoreSurgicalPolicy.matchesKnownAlias("Google Photos", keepAliases))
        assertFalse(PlayStoreSurgicalPolicy.matchesAnchoredTitle("Google Keep", "Google Chrome"))
    }

    @Test
    fun companionAndCloneAppsAreRejectedEvenDuringLaunch() {
        val waScreen = standardScreen(listingNodes("Stickers for WhatsApp", developer = "Random Dev"))
        assertEquals(ScreenDecision.EXIT_WRONG_APP, PlayStoreSurgicalPolicy.evaluateScreen(waScreen, launchState("com.whatsapp", "WhatsApp", elapsedMs = 2000L)).decision)

        val saver = standardScreen(listingNodes("Status Saver for WhatsApp", developer = "Random Dev"))
        assertEquals(ScreenDecision.EXIT_WRONG_APP, PlayStoreSurgicalPolicy.evaluateScreen(saver, launchState("com.whatsapp", "WhatsApp", elapsedMs = 2000L)).decision)

        val wazeGuide = standardScreen(listingNodes("Guide for Waze", developer = "Random Dev"))
        assertEquals(ScreenDecision.EXIT_WRONG_APP, PlayStoreSurgicalPolicy.evaluateScreen(wazeGuide, launchState("com.waze", "Waze", elapsedMs = 2000L)).decision)
    }

    @Test
    fun disjointScriptTrapNeverBypasses() {
        val wazeAnchored = anchoredState("com.waze", "Waze", "Waze", "Waze")
        assertFalse(PlayStoreSurgicalPolicy.matchesAnchoredTitle("Waze", "טיקטוק"))
        val screen = standardScreen(listingNodes("טיקטוק", developer = "TikTok Pte. Ltd."))
        assertEquals(ScreenDecision.EXIT_WRONG_APP, PlayStoreSurgicalPolicy.evaluateScreen(screen, wazeAnchored).decision)
    }

    @Test
    fun userInteractionBeforeBlindLocalizedAnchorRejects() {
        val screen = standardScreen(listingNodes("Mi App Desconocida", developer = "Dev"))
        val st = launchState("com.banco.app", "Bank App", elapsedMs = 2000L, interacted = true)
        assertEquals(ScreenDecision.EXIT_WRONG_APP, PlayStoreSurgicalPolicy.evaluateScreen(screen, st).decision)
    }

    @Test
    fun hardEscapesSearchNavTabsOverflowSubpagesSplitScreenAndTimeout() {
        val search = standardScreen(toolbarNodes() + listOf(node(text = "Search apps", cls = "android.widget.EditText", editable = true)))
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(search, anchoredState()).decision)

        val tabsEn = standardScreen(listOf(node(text = "Games", topDp = 740f), node(text = "Apps", topDp = 740f), node(text = "Books", topDp = 740f)))
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(tabsEn, anchoredState()).decision)

        val tabsHe = standardScreen(listOf(node(text = "משחקים", topDp = 740f), node(text = "אפליקציות", topDp = 740f)))
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(tabsHe, anchoredState()).decision)

        val overflowFlag = standardScreen(listOf(node(text = "Share"), node(text = "Flag as inappropriate")))
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(overflowFlag, anchoredState()).decision)

        val floatingShare = standardScreen(listOf(node(text = "Share")), windowHeightDp = 200f, backing = true)
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(floatingShare, anchoredState()).decision)

        for (sub in listOf("About this app", "Data safety", "Ratings and reviews", "Similar apps", "More by")) {
            val subScreen = standardScreen(toolbarNodes(subpageTitle = sub))
            assertEquals(sub, ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(subScreen, anchoredState()).decision)
        }

        val split = standardScreen(listingNodes("WhatsApp Messenger"), split = true)
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(split, anchoredState()).decision)

        val timeout = standardScreen(toolbarNodes())
        assertEquals(
            ScreenDecision.EXIT_ESCAPE,
            PlayStoreSurgicalPolicy.evaluateScreen(timeout, launchState(elapsedMs = PlayStoreSurgicalPolicy.LAUNCH_TIMEOUT_MS)).decision
        )
    }

    @Test
    fun developerPageRejectedEvenWhenDeveloperNameEqualsAppName() {
        val devPage = standardScreen(
            toolbarNodes() + listOf(
                node(text = "Waze", topDp = 104f, bottomDp = 134f),
                node(text = "All apps", topDp = 160f, bottomDp = 186f),
                node(text = "Install", cls = "android.widget.Button", topDp = 220f, bottomDp = 264f, clickable = true),
                node(text = "Install", cls = "android.widget.Button", topDp = 320f, bottomDp = 364f, clickable = true)
            )
        )
        val st = anchoredState("com.waze", "Waze", "Waze", "Waze")
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(devPage, st).decision)
    }

    @Test
    fun playProtectScanScreenEscapesUnlikeVerifiedBadge() {
        val scanScreen = standardScreen(
            toolbarNodes() + listOf(
                node(text = "Play Protect", topDp = 100f),
                node(text = "No harmful apps found", topDp = 180f)
            )
        )
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(scanScreen, anchoredState()).decision)
    }

    @Test
    fun extraSessionMediaDomainsBlockImagesButAllowApkAndApiHosts() {
        assertTrue(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("play-lh.ggpht.com"))
        assertTrue(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("lh3.googleusercontent.com"))
        assertTrue(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("lh5.ggpht.com"))
        assertTrue(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("gp4.googleusercontent.com"))

        assertFalse(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("gvt1.com"))
        assertFalse(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("dl.google.com"))
        assertFalse(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("play.google.com"))
        assertFalse(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("android.clients.google.com"))
        assertFalse(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("accounts.google.com"))
        assertFalse(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("googleusercontent.com"))
        assertFalse(PlayStoreSurgicalPolicy.isExtraSessionMediaDomain("ggpht.com"))
    }

    @Test
    fun installOnMoreDevicesOnListingDoesNotSuppressScrollGuard() {
        val listing = standardScreen(
            listingNodes(
                "WhatsApp Messenger",
                extraNodes = listOf(node(text = "Install on more devices", topDp = 310f, bottomDp = 336f))
            )
        )
        val anchorRes = PlayStoreSurgicalPolicy.evaluateScreen(listing, launchState())
        assertEquals(ScreenDecision.ALLOW_LISTING, anchorRes.decision)
        assertTrue(anchorRes.shouldAnchorNow)

        val scrolled = standardScreen(
            toolbarNodes(stickyTitle = "WhatsApp Messenger") + listOf(
                node(text = "Install on more devices", topDp = 120f, bottomDp = 146f),
                node(text = "About this app", topDp = 170f, bottomDp = 196f)
            )
        )
        assertEquals(
            ScreenDecision.EXIT_SCROLLED_PAST_HEADER,
            PlayStoreSurgicalPolicy.evaluateScreen(scrolled, anchoredState()).decision
        )
    }

    @Test
    fun mobileDataInAppDescriptionDoesNotTriggerDialog() {
        val carrier = standardScreen(
            listingNodes(
                "Mi Claro",
                developer = "Claro Argentina",
                extraNodes = listOf(node(text = "Controlá tus datos móviles", topDp = 300f, bottomDp = 326f))
            )
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(carrier, launchState("com.clarocolombia.miclaro", "Mi Claro"))
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
    }

    @Test
    fun productQualifierPreventsWhatsAppBusinessMatchingPlainWhatsApp() {
        val waBusinessAliases = PlayStoreSurgicalPolicy.buildKnownAliases("com.whatsapp.w4b", listOf("WhatsApp Business"))
        assertFalse(PlayStoreSurgicalPolicy.matchesKnownAlias("WhatsApp", waBusinessAliases))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("WhatsApp Business", waBusinessAliases))

        val bwAliases = PlayStoreSurgicalPolicy.buildKnownAliases("com.x8bit.bitwarden", listOf("Bitwarden"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Bitwarden Password Manager", bwAliases))
    }

    // ── 5. Regressions from real video screen-20261222-114527.mp4 ────────────────────────────

    @Test
    fun inlineDetailsBottomSheetLoadingDoesNotClickCloseSheet() {
        // Exact frame at 00:04.500 / 00:13.750: "Google Play | ⋮ | ✕ (Cerrar hoja)" while loading
        val nodes = listOf(
            node(text = "Google Play", leftDp = 16f, topDp = 360f, rightDp = 180f, bottomDp = 396f),
            node(desc = "Más opciones", cls = "android.widget.ImageButton", leftDp = 264f, topDp = 356f, rightDp = 308f, bottomDp = 400f, clickable = true),
            node(desc = "Cerrar hoja", cls = "android.widget.ImageButton", leftDp = 308f, topDp = 356f, rightDp = 352f, bottomDp = 400f, clickable = true)
        )
        val screen = standardScreen(nodes, backing = false)
        val res = PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState("com.google.android.apps.tachyon", "Meet", elapsedMs = 1000L))
        assertEquals(ScreenDecision.WAIT_LOADING, res.decision)

        // Even with backing listing window flag, empty inline details sheet must NEVER trigger PROMO_DISMISSABLE or ALLOW_DIALOG
        val resBacking = PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(nodes, backing = true), launchState("com.google.android.apps.tachyon", "Meet", elapsedMs = 1000L))
        assertEquals(ScreenDecision.WAIT_LOADING, resBacking.decision)
    }

    @Test
    fun inlineDetailsBottomSheetListingAnchorsAndScrollsOut() {
        val sheetHeader = listOf(
            node(text = "Google Play", leftDp = 16f, topDp = 340f, rightDp = 180f, bottomDp = 376f),
            node(desc = "Más opciones", cls = "android.widget.ImageButton", leftDp = 264f, topDp = 336f, rightDp = 308f, bottomDp = 380f, clickable = true),
            node(desc = "Cerrar hoja", cls = "android.widget.ImageButton", leftDp = 308f, topDp = 336f, rightDp = 352f, bottomDp = 380f, clickable = true)
        )
        val sheetListing = sheetHeader + listOf(
            node(text = "Google Meet", leftDp = 96f, topDp = 404f, rightDp = 320f, bottomDp = 434f),
            node(text = "Google LLC", leftDp = 96f, topDp = 438f, rightDp = 240f, bottomDp = 458f),
            node(text = "4.4★", leftDp = 24f, topDp = 474f, rightDp = 90f, bottomDp = 496f),
            node(text = "Actualizar", cls = "android.widget.Button", leftDp = 16f, topDp = 520f, rightDp = 344f, bottomDp = 564f, clickable = true)
        )
        val launchRes = PlayStoreSurgicalPolicy.evaluateScreen(
            standardScreen(sheetListing, backing = true),
            launchState("com.google.android.apps.tachyon", "Meet", elapsedMs = 800L)
        )
        assertEquals(ScreenDecision.ALLOW_LISTING, launchRes.decision)
        assertTrue(launchRes.shouldAnchorNow)
        assertEquals("Google Meet", launchRes.observedTitle)

        // Expanded to full screen (title moved up from 404dp to 104dp) stays ALLOW_LISTING
        val expanded = standardScreen(listingNodes("Google Meet", developer = "Google LLC", actionText = "Actualizar", titleTopDp = 104f))
        val anchoredAtSheet = anchoredState("com.google.android.apps.tachyon", "Meet", "Google Meet", "Google LLC", topDp = 404f)
        assertEquals(ScreenDecision.ALLOW_LISTING, PlayStoreSurgicalPolicy.evaluateScreen(expanded, anchoredAtSheet).decision)

        // Scrolling title above sheet header exits immediately
        val scrolledSheet = sheetHeader + listOf(
            node(text = "Novedades", leftDp = 16f, topDp = 410f, rightDp = 200f, bottomDp = 436f),
            node(text = "Correcciones de errores", leftDp = 16f, topDp = 444f, rightDp = 320f, bottomDp = 470f)
        )
        assertEquals(
            ScreenDecision.EXIT_SCROLLED_PAST_HEADER,
            PlayStoreSurgicalPolicy.evaluateScreen(standardScreen(scrolledSheet, fromScroll = true), anchoredAtSheet).decision
        )
    }

    @Test
    fun coldStartNavShellWithPlayPointsBadgeWaitsThenExitsAfterGrace() {
        // Exact frame at 00:05.750 / 00:14.500: empty spinner + top bar (Play Points 11, Bell 3, Avatar I) + bottom nav
        val shellNodes = listOf(
            node(desc = "Play Points", leftDp = 200f, topDp = 36f, rightDp = 256f, bottomDp = 68f, clickable = true),
            node(text = "11", leftDp = 224f, topDp = 40f, rightDp = 252f, bottomDp = 64f),
            node(desc = "Notificaciones", leftDp = 264f, topDp = 36f, rightDp = 300f, bottomDp = 68f, clickable = true),
            node(text = "3", leftDp = 284f, topDp = 34f, rightDp = 298f, bottomDp = 50f),
            node(text = "I", leftDp = 308f, topDp = 36f, rightDp = 348f, bottomDp = 68f, clickable = true),
            node(text = "Juegos", topDp = 740f, bottomDp = 770f),
            node(text = "Apps", topDp = 740f, bottomDp = 770f),
            node(text = "Buscar", topDp = 740f, bottomDp = 770f),
            node(text = "Libros", topDp = 740f, bottomDp = 770f),
            node(text = "Tú", topDp = 740f, bottomDp = 770f)
        )
        val screen = standardScreen(shellNodes)

        // During LAUNCHING before 6s with no user interaction -> WAIT_LOADING
        assertEquals(
            ScreenDecision.WAIT_LOADING,
            PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState("com.google.android.apps.tachyon", "Meet", elapsedMs = 2000L)).decision
        )
        // After 6s -> EXIT_ESCAPE
        assertEquals(
            ScreenDecision.EXIT_ESCAPE,
            PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState("com.google.android.apps.tachyon", "Meet", elapsedMs = 6500L)).decision
        )
        // If user interacted before anchor -> EXIT_ESCAPE immediately
        assertEquals(
            ScreenDecision.EXIT_ESCAPE,
            PlayStoreSurgicalPolicy.evaluateScreen(screen, launchState("com.google.android.apps.tachyon", "Meet", elapsedMs = 500L, interacted = true)).decision
        )
        // Once in Phase.LISTING -> EXIT_ESCAPE immediately
        assertEquals(
            ScreenDecision.EXIT_ESCAPE,
            PlayStoreSurgicalPolicy.evaluateScreen(screen, anchoredState("com.google.android.apps.tachyon", "Meet", "Google Meet")).decision
        )
    }

    @Test
    fun warmHomeFeedFlashWaitsBrieflyThenExitsAt1200ms() {
        val warmHome = standardScreen(
            listOf(
                node(text = "Para ti", topDp = 120f, bottomDp = 148f),
                node(text = "Instalar", cls = "android.widget.Button", topDp = 240f, bottomDp = 280f, clickable = true),
                node(text = "Juegos", topDp = 740f, bottomDp = 770f),
                node(text = "Apps", topDp = 740f, bottomDp = 770f)
            )
        )
        assertEquals(
            ScreenDecision.WAIT_LOADING,
            PlayStoreSurgicalPolicy.evaluateScreen(warmHome, launchState(elapsedMs = 400L)).decision
        )
        assertEquals(
            ScreenDecision.EXIT_ESCAPE,
            PlayStoreSurgicalPolicy.evaluateScreen(warmHome, launchState(elapsedMs = 1300L)).decision
        )
    }

    @Test
    fun playPointsPillInTopBarDoesNotFalseExitListingButPlayPointsScreenExits() {
        val listingWithPill = standardScreen(
            listingNodes(
                "WhatsApp Messenger",
                extraNodes = listOf(
                    node(desc = "Play Points", leftDp = 190f, topDp = 36f, rightDp = 246f, bottomDp = 68f, clickable = true),
                    node(text = "11", leftDp = 214f, topDp = 40f, rightDp = 242f, bottomDp = 64f),
                    node(text = "3", leftDp = 278f, topDp = 36f, rightDp = 294f, bottomDp = 52f),
                    node(text = "I", leftDp = 308f, topDp = 36f, rightDp = 348f, bottomDp = 68f, clickable = true)
                )
            )
        )
        assertEquals(ScreenDecision.ALLOW_LISTING, PlayStoreSurgicalPolicy.evaluateScreen(listingWithPill, anchoredState()).decision)

        val playPointsScreen = standardScreen(
            toolbarNodes() + listOf(
                node(text = "Play Points", topDp = 100f, bottomDp = 130f),
                node(text = "Ganar", topDp = 160f, bottomDp = 190f),
                node(text = "Beneficios", topDp = 160f, bottomDp = 190f)
            )
        )
        assertEquals(ScreenDecision.EXIT_ESCAPE, PlayStoreSurgicalPolicy.evaluateScreen(playPointsScreen, anchoredState()).decision)
    }

    @Test
    fun promoSheetWithExplicitNoThanksStillDismissesWithoutClickingGenericClose() {
        val promo = standardScreen(
            listOf(
                node(text = "Try Play Pass free", topDp = 480f, bottomDp = 510f),
                node(text = "No thanks", cls = "android.widget.Button", topDp = 580f, bottomDp = 620f, clickable = true)
            )
        )
        assertEquals(ScreenDecision.PROMO_DISMISSABLE, PlayStoreSurgicalPolicy.evaluateScreen(promo, launchState()).decision)

        val genericCloseSheet = standardScreen(
            listOf(
                node(text = "Google Play", topDp = 420f, bottomDp = 450f),
                node(desc = "Cerrar hoja", cls = "android.widget.ImageButton", topDp = 420f, bottomDp = 460f, clickable = true)
            )
        )
        assertEquals(ScreenDecision.WAIT_LOADING, PlayStoreSurgicalPolicy.evaluateScreen(genericCloseSheet, launchState()).decision)
    }

    @Test
    fun safePreAnchorClickRecognizesUpdateInstallAndMoreDetailsOnly() {
        assertTrue(PlayStoreSurgicalPolicy.isSafePreAnchorClick(listOf("Actualizar")))
        assertTrue(PlayStoreSurgicalPolicy.isSafePreAnchorClick(listOf("Install")))
        assertTrue(PlayStoreSurgicalPolicy.isSafePreAnchorClick(listOf("Más detalles")))
        assertTrue(PlayStoreSurgicalPolicy.isSafePreAnchorClick(listOf("Skip")))

        assertFalse(PlayStoreSurgicalPolicy.isSafePreAnchorClick(listOf("Buscar")))
        assertFalse(PlayStoreSurgicalPolicy.isSafePreAnchorClick(listOf("Juegos")))
        assertFalse(PlayStoreSurgicalPolicy.isSafePreAnchorClick(listOf("WhatsApp LLC")))
    }

    @Test
    fun meetWalletFilesAndSpanishGoogleAppsMatchImmediately() {
        val meet = PlayStoreSurgicalPolicy.buildKnownAliases("com.google.android.apps.tachyon", listOf("Meet"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Google Meet", meet))

        val wallet = PlayStoreSurgicalPolicy.buildKnownAliases("com.google.android.apps.walletnfcrel", listOf("Billetera"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Billetera de Google", wallet))

        val msgs = PlayStoreSurgicalPolicy.buildKnownAliases("com.google.android.apps.messaging", listOf("Mensajes"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Mensajes de Google", msgs))

        val files = PlayStoreSurgicalPolicy.buildKnownAliases("com.google.android.apps.nbu.files", listOf("Files"))
        assertTrue(PlayStoreSurgicalPolicy.matchesKnownAlias("Files de Google", files))
    }

    @Test
    fun updateListingWithWhatsNewBelowButtonDoesNotFalseExit() {
        val d = 1.5f
        val screen = standardScreen(
            listingNodes(
                "Horarios Halájicos",
                developer = "Or",
                actionText = "Actualizar",
                titleTopDp = 96f,
                d = d,
                statusDp = 24f,
                extraNodes = listOf(
                    node(text = "Novedades", leftDp = 16f, topDp = 290f, rightDp = 200f, bottomDp = 316f, d = d)
                )
            ),
            widthDp = 320f, heightDp = 426f, d = d, statusDp = 24f
        )
        val res = PlayStoreSurgicalPolicy.evaluateScreen(
            screen,
            launchState("com.horarios.halajicos", "Horarios Halájicos de Or", elapsedMs = 1000L)
        )
        assertEquals(ScreenDecision.ALLOW_LISTING, res.decision)
        assertTrue(res.shouldAnchorNow)
    }
}
