package com.example.universalmediainstaller

import com.example.universalmediainstaller.model.Quality
import com.example.universalmediainstaller.util.ProfilePhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePhotoTest {
    @Test fun profileLinksGetAPhotoLink() {
        assertEquals("https://www.instagram.com/some.user_1/avatar/", ProfilePhoto.linkFor("https://www.instagram.com/some.user_1?igsh=abc=="))
        assertEquals("https://www.instagram.com/user/avatar/", ProfilePhoto.linkFor("https://instagram.com/user/"))
        assertEquals("https://www.tiktok.com/@user.x/avatar", ProfilePhoto.linkFor("https://www.tiktok.com/@user.x?_t=1&_r=1"))
        assertEquals("https://x.com/user/photo", ProfilePhoto.linkFor("https://twitter.com/user"))
    }

    @Test fun otherLinksDoNot() {
        for (u in listOf(
            "https://www.instagram.com/p/ABC123/", "https://www.instagram.com/reel/ABC/", "https://www.instagram.com/explore/",
            "https://www.instagram.com/stories/user/1/", "https://www.tiktok.com/@user/video/123", "https://x.com/user/status/1",
            "https://x.com/home", "https://www.youtube.com/@user", "https://netflix.com/user"
        )) assertNull(u, ProfilePhoto.linkFor(u))
        for (u in listOf("https://www.instagram.com/user/avatar/", "https://www.tiktok.com/@user/avatar", "https://x.com/user/photo"))
            assertTrue(u, ProfilePhoto.isPhotoLink(u))
        assertFalse(ProfilePhoto.isPhotoLink("https://x.com/user/status/1/photo/1"))
    }

    @Test fun resolutionSort() {
        assertEquals("res", Quality.resolutionSort(Quality.BEST))
        assertEquals("res:1080", Quality.resolutionSort("1080p"))
    }
}
