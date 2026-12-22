package io.github.iampopovich.aikit.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HfAuthTest {
    @Test
    fun `token goes only to huggingface dot co`() {
        assertEquals(mapOf("Authorization" to "Bearer hf_test"), HfAuth.headers("https://huggingface.co/a/b/resolve/x/m.litertlm", "hf_test"))
        assertEquals(emptyMap<String, String>(), HfAuth.headers("https://cdn-lfs.huggingface.co/x", "hf_test"))
        assertEquals(emptyMap<String, String>(), HfAuth.headers("https://huggingface.co/a", null))
        assertEquals(emptyMap<String, String>(), HfAuth.headers("not a url", "hf_test"))
        assertTrue(HfAuth.isHfHost("https://huggingface.co/x"))
        assertFalse(HfAuth.isHfHost("https://evil.example/huggingface.co"))
    }
}
