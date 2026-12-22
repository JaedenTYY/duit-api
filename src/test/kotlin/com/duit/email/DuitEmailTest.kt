package com.duit.email

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DuitEmailTest {
    @Test
    fun `carries the same words and link as HTML and plain text, and escapes them`() {
        val link = "https://app.example.test/reset-password#token=abc_-1"
        val email = duitEmail("person@example.test", "Title", "Fish & <b>chips</b>", "Choose" to link, "Note")

        assertThat(email.subject).isEqualTo("Title")
        assertThat(email.plainText).isEqualTo("Title\n\nFish & <b>chips</b>\n\nChoose: $link\n\nNote")
        assertThat(email.html).contains("href=\"$link\"", "Fish &amp; &lt;b&gt;chips&lt;/b&gt;", "Note").doesNotContain("<b>", "<img")
    }

    @Test
    fun `leaves out the button and the copy-this-link line when there is no link`() {
        val email = duitEmail("person@example.test", "Title", "Intro", null, "Note")
        assertThat(email.html).doesNotContain("<a ", "Button not working")
        assertThat(email.plainText).isEqualTo("Title\n\nIntro\n\nNote")
    }
}
