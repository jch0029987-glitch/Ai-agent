package com.jeremy.ai.agent

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telephony.SmsManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay

enum class MessageChannel {
    MESSENGER,
    APP_UI,
    SMS
}

data class PendingMessageAction(
    val channel: MessageChannel,
    val recipient: String,
    val text: String,
    val packageName: String = MessengerAutomationController.PACKAGE_MESSENGER
)

object MessengerAutomationController {

    const val PACKAGE_MESSENGER = "com.facebook.orca"
    const val PACKAGE_WHATSAPP = "com.whatsapp"
    const val PACKAGE_TELEGRAM = "org.telegram.messenger"
    const val PACKAGE_SIGNAL = "org.thoughtcrime.securesms"
    const val PACKAGE_MESSAGES = "com.google.android.apps.messaging"

    @Volatile
    var activeService: AccessibilityService? = null

    data class SendResult(
        val success: Boolean,
        val message: String,
        val populatedText: Boolean = false,
        val sentClicked: Boolean = false
    )

    fun resolvePackageForName(appHint: String?): String {
        return when (appHint?.trim()?.lowercase()) {
            "messenger", "fb", "facebook", "facebook messenger" -> PACKAGE_MESSENGER
            "whatsapp", "wa" -> PACKAGE_WHATSAPP
            "telegram", "tg" -> PACKAGE_TELEGRAM
            "signal" -> PACKAGE_SIGNAL
            "messages", "sms", "rcs", "text", "imessage" -> PACKAGE_MESSAGES
            else -> PACKAGE_MESSAGES
        }
    }

    fun isAccessibilityReady(): Boolean = activeService != null

    /**
     * Primary Accessibility UI automation entry point.
     * Opens the target app if needed, populates the message composer, and optionally taps Send.
     */
    suspend fun typeAndOptionallySend(
        context: Context,
        text: String,
        autoSend: Boolean = false,
        packageName: String = PACKAGE_MESSAGES,
        launchDelayMs: Long = 900L
    ): SendResult {
        val service = activeService
            ?: return SendResult(
                success = false,
                message = "AgentAccessibilityService is not connected. Enable it in Accessibility settings first."
            )

        val currentPkg = service.rootInActiveWindow?.packageName?.toString()
        if (currentPkg != packageName) {
            launchApp(context, packageName)
            delay(launchDelayMs)
        }

        val root = service.rootInActiveWindow
            ?: return SendResult(
                success = false,
                message = "Could not read active window for $packageName."
            )

        val inputNode = findEditableInputNode(root)
            ?: return SendResult(
                success = false,
                message = "No message input box found on screen. Open a chat thread first and try again."
            )

        val inserted = insertTextIntoNode(context, inputNode, text)
        if (!inserted) {
            return SendResult(
                success = false,
                message = "Found the message input field, but could not insert text automatically."
            )
        }

        if (!autoSend) {
            return SendResult(
                success = true,
                message = "Typed message into $packageName composer. Say \"send it\" to send.",
                populatedText = true,
                sentClicked = false
            )
        }

        delay(250)
        val updatedRoot = service.rootInActiveWindow ?: root
        val sendNode = findSendButtonNode(updatedRoot)
        val clickedSend = sendNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true

        return if (clickedSend) {
            SendResult(
                success = true,
                message = "Sent message via $packageName.",
                populatedText = true,
                sentClicked = true
            )
        } else {
            SendResult(
                success = true,
                message = "Typed message into $packageName, but couldn't tap Send automatically.",
                populatedText = true,
                sentClicked = false
            )
        }
    }

    suspend fun sendViaAccessibility(
        context: Context,
        text: String,
        autoSend: Boolean = false,
        packageName: String = PACKAGE_MESSAGES
    ): SendResult {
        return typeAndOptionallySend(
            context = context,
            text = text,
            autoSend = autoSend,
            packageName = packageName
        )
    }

    /**
     * Explicit SMS helper (SMS/MMS only; does not use RCS).
     */
    fun sendSmsDirect(context: Context, phoneNumber: String, message: String): SendResult {
        return try {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            smsManager.sendTextMessage(phoneNumber, null, message, null, null)
            SendResult(
                success = true,
                message = "Sent SMS to $phoneNumber.",
                populatedText = true,
                sentClicked = true
            )
        } catch (e: SecurityException) {
            openSmsComposer(context, phoneNumber, message)
            SendResult(
                success = false,
                message = "Missing SEND_SMS permission (${e.localizedMessage}); opened SMS composer instead."
            )
        } catch (e: Throwable) {
            openSmsComposer(context, phoneNumber, message)
            SendResult(
                success = false,
                message = "Direct SMS failed (${e.localizedMessage}); opened SMS composer instead."
            )
        }
    }

    fun openSmsComposer(context: Context, phoneNumber: String, message: String): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phoneNumber)}")).apply {
                putExtra("sms_body", message)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun launchApp(context: Context, packageName: String): Boolean {
        return runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } ?: return false
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun insertTextIntoNode(
        context: Context,
        inputNode: AccessibilityNodeInfo,
        text: String
    ): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return true
        }

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("muse_message", text))
        inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return inputNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    private fun findEditableInputNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var fallbackEditable: AccessibilityNodeInfo? = null

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable) {
                val hint = node.hintText?.toString()?.lowercase().orEmpty()
                val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
                val text = node.text?.toString()?.lowercase().orEmpty()
                if (
                    hint.contains("message") ||
                    hint.contains("chat") ||
                    hint.contains("rcs") ||
                    hint.contains("sms") ||
                    desc.contains("message") ||
                    text == "aa"
                ) {
                    return node
                }
                if (fallbackEditable == null) {
                    fallbackEditable = node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return fallbackEditable
    }

    private fun findSendButtonNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val isSend = desc == "send" ||
                text == "send" ||
                desc.startsWith("send ") ||
                desc.contains("send message") ||
                desc.contains("send chat")

            if (isSend && (node.isClickable || node.parent?.isClickable == true)) {
                return if (node.isClickable) node else node.parent
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }
}
