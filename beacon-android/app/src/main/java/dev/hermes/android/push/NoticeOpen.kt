package dev.hermes.android.push

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.hermes.android.core.digest

internal const val NOTICE_SESSION_EXTRA = "notice_session"
internal const val NOTICE_KIND_EXTRA = "notice_kind"

internal data class NoticeTapHint(val session: String, val kind: String)

internal fun noticeTapHint(session: String?, kind: String?): NoticeTapHint? =
    if (session != null && kind != null && kind != "incoming_call" && validOpaque(session) && validOpaque(kind))
        NoticeTapHint(session, kind)
    else null

internal fun noticeIntent(context: Context, source: String, event: String, kind: String = "", session: String = ""): Intent {
    val hint = noticeTapHint(session, kind)
    return Intent(context, dev.hermes.android.BeaconActivity::class.java)
        .setData(Uri.parse("hermes://activity/${"$source\u0000$event".digest()}"))
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra("push_source", source).putExtra("push_event", event)
        .apply {
            if (hint != null) {
                putExtra(NOTICE_SESSION_EXTRA, hint.session)
                putExtra(NOTICE_KIND_EXTRA, hint.kind)
            }
        }
}
