package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyMediaPolicyTest {

    @Test
    fun blocksCoverArtVideoAndCanvasDomains() {
        assertTrue(SpotifyMediaPolicy.isBlockedMediaDomain("i.scdn.co"))
        assertTrue(SpotifyMediaPolicy.isBlockedMediaDomain("I.SCDN.CO."))
        assertTrue(SpotifyMediaPolicy.isBlockedMediaDomain("mosaic.scdn.co"))
        assertTrue(SpotifyMediaPolicy.isBlockedMediaDomain("seed-mix-image.spotifycdn.com"))
        assertTrue(SpotifyMediaPolicy.isBlockedMediaDomain("video-fa.scdn.co"))
        assertTrue(SpotifyMediaPolicy.isBlockedMediaDomain("canvaz.scdn.co"))
        assertTrue(SpotifyMediaPolicy.isBlockedMediaDomain("sub.i.scdn.co"))
    }

    @Test
    fun preservesAudioAndRootDomains() {
        assertFalse(SpotifyMediaPolicy.isBlockedMediaDomain("scdn.co"))
        assertFalse(SpotifyMediaPolicy.isBlockedMediaDomain("audio-fa.scdn.co"))
        assertFalse(SpotifyMediaPolicy.isBlockedMediaDomain("audio-ak-spotify-com.akamaized.net"))
        assertFalse(SpotifyMediaPolicy.isBlockedMediaDomain("api.spotify.com"))
        assertFalse(SpotifyMediaPolicy.isBlockedMediaDomain("open.spotify.com"))
        assertFalse(SpotifyMediaPolicy.isBlockedMediaDomain("evil-i.scdn.co"))
        assertFalse(SpotifyMediaPolicy.isBlockedMediaDomain(null))
        assertFalse(SpotifyMediaPolicy.isBlockedMediaDomain(""))
    }

    @Test
    fun respectsSuspendedAndRomOffline() {
        assertTrue(SpotifyMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(SpotifyMediaPolicy.isEffectivelyActive(switchEnabled = false, lockSuiteSuspended = false, isRomOffline = false))
        assertFalse(SpotifyMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = true, isRomOffline = false))
        assertFalse(SpotifyMediaPolicy.isEffectivelyActive(switchEnabled = true, lockSuiteSuspended = false, isRomOffline = true))
    }
}
