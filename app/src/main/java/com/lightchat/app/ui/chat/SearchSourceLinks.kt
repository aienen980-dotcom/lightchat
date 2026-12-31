package com.lightchat.app.ui.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.View
import android.widget.Toast
import com.lightchat.app.R
import com.lightchat.app.network.search.SearchEvidence
import com.lightchat.app.ui.PressAlertDialogBuilder

/** Only the expanded appendix creates spans. No remote content is loaded by a bind. */
internal object SearchSourceLinks {
    private val citation = Regex("""(?<!\\)\[([1-9]\d{0,5})](?!\()""")

    fun unmatched(markdown: String, known: Set<Int>): List<Int> {
        var fenced = false
        return markdown.lineSequence().flatMap { line ->
            if (line.trimStart().let { it.startsWith("~~~") || it.startsWith("\u0060\u0060\u0060") }) {
                fenced = !fenced
                emptySequence()
            } else if (fenced) emptySequence()
            else {
                // Ignore code spans, not any other text on the same line.
                val plain = line.split('\u0060').filterIndexed { i, _ -> i % 2 == 0 }
                plain.asSequence().flatMap { citation.findAll(it) }.map { it.groupValues[1].toInt() }
            }
        }.filter { it !in known && it !in 1900..2100 }.distinct().take(8).toList()
    }

    fun render(context: Context, answer: AnswerRenderWindow, current: () -> Boolean): CharSequence {
        val out = SpannableStringBuilder()
        val missing = unmatched(answer.markdown, answer.sources.map { it.number }.toSet())
        if (missing.isNotEmpty()) {
            out.append(context.getString(R.string.chat_search_unmatched, missing.joinToString(" ") { "[$it]" }))
        }
        for (source in answer.sources) {
            if (out.isNotEmpty()) out.append("\n\n")
            val start = out.length
            out.append("${source.number}. ${source.title}")
            source.url?.let { link ->
                out.setSpan(object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        if (current()) confirm(widget.context, link, current)
                    }
                }, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val type = if (source.url == null) null else context.getString(when (SearchEvidence.kind(source.domain)) {
                SearchEvidence.Kind.PUBLISHER -> R.string.chat_search_source_publisher
                SearchEvidence.Kind.COMMUNITY -> R.string.chat_search_source_community
                SearchEvidence.Kind.AGGREGATOR -> R.string.chat_search_source_aggregator
                SearchEvidence.Kind.WEB -> R.string.chat_search_source_web
            })
            val score = source.score?.let { context.getString(R.string.chat_search_score, it.toString()) }
            val info = listOfNotNull(source.domain.takeIf { it.isNotBlank() }, type,
                source.publishedAt?.take(10), score).joinToString(" · ")
            if (info.isNotBlank()) out.append("\n").append(info)
        }
        return out
    }

    private fun confirm(context: Context, link: String, current: () -> Boolean) {
        val url = SearchEvidence.publicUrl(link) ?: return
        PressAlertDialogBuilder(context)
            .setTitle(R.string.chat_search_confirm)
            .setMessage(url)
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.chat_search_open) { _, _ ->
                if (current()) try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (_: Exception) {
                    Toast.makeText(context, R.string.chat_search_no_browser, Toast.LENGTH_SHORT).show()
                }
            }.show()
    }
}
