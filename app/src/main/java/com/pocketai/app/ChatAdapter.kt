package com.pocketai.app

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import io.noties.markwon.Markwon
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonConfiguration

class ChatAdapter(
    private val context: Context,
    private val messages: MutableList<ChatMessage>,
    private val onExport: (ChatMessage) -> Unit,
    private val onCopy: (ChatMessage) -> Unit,
    private val onSpeak: (ChatMessage) -> Unit = {},
    private val speakingMessageId: () -> String? = { null },
) : RecyclerView.Adapter<ChatAdapter.MessageHolder>() {
    private val markdown = Markwon.builder(context).usePlugin(object : AbstractMarkwonPlugin() {
        override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
            builder.linkResolver { view, destination ->
                val uri = Uri.parse(destination)
                if (uri.scheme?.lowercase() !in listOf("http", "https") || uri.host.isNullOrBlank()) {
                    Toast.makeText(view.context, "Ce lien ne correspond pas à une page web.", Toast.LENGTH_SHORT).show()
                } else {
                    try {
                        view.context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (_: Exception) {
                        Toast.makeText(view.context, "Aucun navigateur disponible.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }).build()

    override fun getItemCount(): Int = messages.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageHolder {
        val root = FrameLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val card = MaterialCardView(context).apply {
            radius = dp(18).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
        }
        root.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
        }
        card.addView(content)
        val heading = TextView(context).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#B7C6DE"))
        }
        val body = TextView(context).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#F1F4FA"))
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(6))
            setLinkTextColor(Color.parseColor("#A4C8FF"))
        }
        val progress = TextView(context).apply {
            textSize = 12f
            text = "Réponse en cours…"
            setTextColor(Color.parseColor("#B7C6DE"))
        }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        val copy = action("Copier")
        val export = action("Enregistrer")
        val share = action("Partager")
        val speak = action("Lire")
        actions.addView(copy, LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(export, LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(share, LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(speak, LinearLayout.LayoutParams(0, dp(48), 1f))
        content.addView(heading)
        content.addView(body)
        content.addView(progress)
        content.addView(actions)
        return MessageHolder(root, card, heading, body, progress, actions, copy, export, share, speak)
    }

    override fun onBindViewHolder(holder: MessageHolder, position: Int) {
        val message = messages[position]
        val layout = holder.card.layoutParams as FrameLayout.LayoutParams
        layout.marginStart = if (message.isUser) dp(36) else 0
        layout.marginEnd = if (message.isUser) 0 else dp(12)
        holder.card.layoutParams = layout
        holder.card.setCardBackgroundColor(Color.parseColor(if (message.isUser) "#21395E" else "#1B2433"))
        holder.card.strokeColor = Color.parseColor(if (message.isUser) "#375887" else "#303D50")
        holder.heading.text = if (message.isUser) "Vous" else "PocketAI"
        bindContent(holder, message)
    }

    override fun onBindViewHolder(holder: MessageHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.any { it === CONTENT_PAYLOAD }) {
            bindContent(holder, messages[position])
        } else {
            onBindViewHolder(holder, position)
        }
    }

    fun notifyMessageContentChanged(position: Int) {
        if (position in messages.indices) notifyItemChanged(position, CONTENT_PAYLOAD)
    }

    private fun bindContent(holder: MessageHolder, message: ChatMessage) {
        // The ViewModel sanitizes streaming snapshots away from the UI thread.
        val visible = if (message.isUser || message.isStreaming) message.content else ResponseText.visible(message.content)
        if (message.isStreaming && holder.streamingMessageId == message.id) {
            renderStreamingBody(holder, visible)
            return
        }
        holder.streamingMessageId = if (message.isStreaming) message.id else null
        holder.renderedPreview = null
        if (message.isUser) {
            holder.body.setTextIsSelectable(true)
            holder.body.movementMethod = null
            holder.body.text = visible
        } else if (message.isStreaming) {
            // Streaming stays deliberately plain-text. Markdown parsing every update would
            // trigger expensive spans/layout while RecyclerView is following the bottom.
            holder.body.setTextIsSelectable(false)
            holder.body.movementMethod = null
            renderStreamingBody(holder, visible)
        } else {
            holder.body.setTextIsSelectable(false)
            holder.body.movementMethod = LinkMovementMethod.getInstance()
            markdown.setMarkdown(holder.body, visible.ifBlank { "Aucune réponse reçue." })
        }
        holder.progress.visibility = if (message.isStreaming) View.VISIBLE else View.GONE
        holder.actions.visibility = if (message.isStreaming || visible.isBlank()) View.GONE else View.VISIBLE
        holder.export.visibility = if (message.isUser) View.GONE else View.VISIBLE
        holder.speak.visibility = if (message.isUser) View.GONE else View.VISIBLE
        if (message.isStreaming) return
        holder.speak.text = if (speakingMessageId() == message.id) "Stop" else "Lire"
        holder.speak.contentDescription = if (speakingMessageId() == message.id) "Arrêter la lecture" else "Lire la réponse"
        holder.copy.setOnClickListener { onCopy(message) }
        holder.export.setOnClickListener { onExport(message) }
        holder.speak.setOnClickListener { onSpeak(message) }
        holder.share.setOnClickListener {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, visible)
                putExtra(Intent.EXTRA_TITLE, "Réponse PocketAI")
            }
            try {
                context.startActivity(Intent.createChooser(shareIntent, "Partager la réponse"))
            } catch (_: Exception) {
                Toast.makeText(context, "Aucune application de partage disponible.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderStreamingBody(holder: MessageHolder, visible: String) {
        val old = holder.renderedPreview
        if (old == visible) return
        if (StreamingPreview.canAppend(old, visible)) {
            holder.body.append(visible, checkNotNull(old).length, visible.length)
        } else {
            // Editable buffering lets TextView keep its layout and update the
            // affected paragraph instead of resetting the whole reply on each token.
            holder.body.setText(visible.ifBlank { "Préparation de la réponse…" }, TextView.BufferType.EDITABLE)
        }
        holder.renderedPreview = visible
    }

    private fun action(label: String) = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = label
        textSize = 11f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        insetTop = dp(2)
        insetBottom = dp(2)
        setPadding(dp(3), 0, dp(3), 0)
        setTextColor(Color.parseColor("#BBD5FC"))
        backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        strokeWidth = 0
        contentDescription = "$label le message"
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    private companion object {
        val CONTENT_PAYLOAD = Any()
    }

    class MessageHolder(
        view: View,
        val card: MaterialCardView,
        val heading: TextView,
        val body: TextView,
        val progress: TextView,
        val actions: LinearLayout,
        val copy: MaterialButton,
        val export: MaterialButton,
        val share: MaterialButton,
        val speak: MaterialButton,
    ) : RecyclerView.ViewHolder(view) {
        var streamingMessageId: String? = null
        var renderedPreview: String? = null
    }
}
