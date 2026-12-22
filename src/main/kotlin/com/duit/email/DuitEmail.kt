package com.duit.email

import org.springframework.web.util.HtmlUtils

/**
 * One layout for every Duit email, as HTML and as plain text. Email apps drop stylesheets, flexbox and often
 * images, so this is tables with inline styles and no pictures.
 */
fun duitEmail(to: String, title: String, intro: String, button: Pair<String, String>?, note: String): EmailMessage {
    fun paragraph(text: String, style: String) =
        """<p style="margin:0 0 20px;$style">${HtmlUtils.htmlEscape(text)}</p>"""

    val action = button?.let { (label, link) ->
        val url = HtmlUtils.htmlEscape(link)
        """
        <table role="presentation" cellpadding="0" cellspacing="0" style="margin:4px 0 24px"><tr>
          <td bgcolor="#0e5a52" style="border-radius:14px">
            <a href="$url" style="display:inline-block;padding:15px 28px;border-radius:14px;color:#ffffff;font-size:16px;font-weight:600;text-decoration:none">${HtmlUtils.htmlEscape(label)}</a>
          </td>
        </tr></table>
        """
    }.orEmpty()
    val fallback = button?.let { (_, link) ->
        val url = HtmlUtils.htmlEscape(link)
        """
        <p style="margin:0;padding-top:20px;border-top:1px solid #e4e0d7;color:#6e6a62;font-size:13px;line-height:20px">
          Button not working? Copy this link into your browser:<br>
          <a href="$url" style="color:#0e5a52;word-break:break-all">$url</a>
        </p>
        """
    }.orEmpty()

    val html = """
        <!DOCTYPE html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width,initial-scale=1">
          <meta name="color-scheme" content="light">
          <title>${HtmlUtils.htmlEscape(title)}</title>
        </head>
        <body style="margin:0;padding:0;background:#f7f5f0">
        <table role="presentation" width="100%" cellpadding="0" cellspacing="0" bgcolor="#f7f5f0"><tr><td align="center" style="padding:32px 16px">
          <table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="max-width:520px;border-collapse:separate;border:1px solid #e4e0d7;border-radius:18px;overflow:hidden;font-family:Inter,-apple-system,BlinkMacSystemFont,'Segoe UI',Helvetica,Arial,sans-serif">
            <tr><td bgcolor="#073029" style="padding:22px 32px;border-bottom:3px solid #d9a23a;color:#ffffff;font-size:28px;line-height:32px;font-weight:700;letter-spacing:-1px">duit</td></tr>
            <tr><td bgcolor="#ffffff" style="padding:32px">
              <h1 style="margin:0 0 12px;color:#1c1b19;font-size:24px;line-height:31px;font-weight:700;letter-spacing:-0.4px">${HtmlUtils.htmlEscape(title)}</h1>
              ${paragraph(intro, "color:#57534c;font-size:16px;line-height:25px")}
              $action
              ${paragraph(note, "color:#57534c;font-size:14px;line-height:22px")}
              $fallback
            </td></tr>
          </table>
          <p style="margin:20px 0 0;color:#6e6a62;font-family:Arial,sans-serif;font-size:12px;line-height:18px">Duit sent this about your account. Replies aren't read.</p>
        </td></tr></table>
        </body>
        </html>
    """.trimIndent()
    val plainText = listOfNotNull(title, intro, button?.let { (label, link) -> "$label: $link" }, note).joinToString("\n\n")
    return EmailMessage(to, title, plainText, html)
}
