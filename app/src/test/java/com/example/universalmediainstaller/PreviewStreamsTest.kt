package com.example.universalmediainstaller

import com.example.universalmediainstaller.player.PreviewStreams
import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewStreamsTest {
    @Test fun cookiesAreSentAsTheSiteGaveThem() {
        assertEquals("a=1; tt_chain_token=ab+/c==; e=x\"y",
            PreviewStreams.cookies("a=1; Domain=.tiktok.com; Path=/; Secure; Expires=99; tt_chain_token=\"ab+/c==\"; Domain=.tiktok.com; e=\"x\\\"y\"; Path=/"))
        assertEquals("", PreviewStreams.cookies(""))
    }
}
