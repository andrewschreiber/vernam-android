// Vernam: the one-time-pad layer (https://github.com/andrewschreiber/vernam, SPEC-v0).
// All Vernam code lives in this module, so upstream (Signal-Android) merges touch only small
// "// VERNAM:" hooks in app code. See vernam/README.md and VERNAM.md.

plugins {
  id("signal-library")
}

android {
  namespace = "chat.vernam"

  defaultConfig {
    consumerProguardFiles("consumer-rules.pro")
  }
}

// libvernam_ffi.so is a build output of ~/git/vernam (crates/vernam-ffi), copied here by
// vernam/scripts/sync-ffi.sh. It is gitignored. vernam/FFI_REV pins the core revision that the
// committed bindings (src/main/java/chat/vernam/ffi/vernam_ffi.kt) belong to, and sync-ffi.sh writes
// the revision it built next to the .so files (jniLibs/VERNAM_FFI_REV). A missing library, or one
// built from another revision, fails here instead of at the first pad call ("UniFFI API checksum
// mismatch").
val vernamAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val checkVernamNative = tasks.register("checkVernamNative") {
  val jniLibs = layout.projectDirectory.dir("src/main/jniLibs").asFile
  val revFile = layout.projectDirectory.file("FFI_REV").asFile
  val siblingsFile = layout.projectDirectory.file("FFI_SIBLINGS").asFile
  val abis = vernamAbis
  inputs.dir(jniLibs).optional()
  inputs.file(revFile)
  inputs.file(siblingsFile)
  doLast {
    val missing = abis.filter { !jniLibs.resolve("$it/libvernam_ffi.so").isFile }
    if (missing.isNotEmpty()) {
      throw GradleException(
        "libvernam_ffi.so is missing for $missing. Run vernam/scripts/sync-ffi.sh " +
          "(it builds ~/git/vernam crates/vernam-ffi for Android and copies the outputs)."
      )
    }
    val pinned = revFile.readText().trim()
    val stamp = jniLibs.resolve("VERNAM_FFI_REV").takeIf { it.isFile }?.readText()?.trim()
    if (stamp != pinned) {
      throw GradleException(
        "libvernam_ffi.so was built from core ${stamp ?: "(unknown revision)"}, but vernam/FFI_REV pins $pinned. " +
          "Run vernam/scripts/sync-ffi.sh to rebuild it at the pinned revision."
      )
    }
    // The core builds against sibling checkouts (vernam-otp, camera-entropy) that FFI_REV does not cover.
    val siblings = siblingsFile.readText().trim()
    val siblingStamp = jniLibs.resolve("VERNAM_FFI_SIBLINGS").takeIf { it.isFile }?.readText()?.trim()
    if (siblingStamp != siblings) {
      throw GradleException(
        "libvernam_ffi.so was built against siblings [${siblingStamp?.replace('\n', ',') ?: "unknown"}], but vernam/FFI_SIBLINGS pins " +
          "[${siblings.replace('\n', ',')}]. Run vernam/scripts/sync-ffi.sh to rebuild it at the pinned revisions."
      )
    }
  }
}

// The VERNAM: hooks in upstream files. A merge that resolves a conflict by taking upstream's side
// drops a hook without a compile error (the app still builds, and pad messages silently break or
// leak). Each entry is a file and a string its hook line must contain.
val vernamHooks = listOf(
  "app/src/main/java/org/thoughtcrime/securesms/conversation/AttachmentKeyboard.java" to "no location picker without a Maps key",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ChatScreen.kt" to "- MediaKeyboardTab.GIF, // VERNAM",
  "app/src/main/java/org/thoughtcrime/securesms/giph/ui/GiphyActivity.java" to "chat.vernam.VernamFeatures.GIF_SEARCH",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationFragment.kt" to "gifSearchAvailable && chat.vernam.VernamFeatures.GIF_SEARCH",
  "app/src/main/java/org/thoughtcrime/securesms/sms/MessageSender.java" to "VernamOutgoing.prepare(",
  "app/src/main/java/org/thoughtcrime/securesms/util/SignalServiceTransformExtensions.kt" to "VernamOutgoing.seal(",
  "app/src/main/java/org/thoughtcrime/securesms/jobs/IndividualSendJobV2.kt" to "VernamOutgoing.willSeal(",
  "app/src/main/java/org/thoughtcrime/securesms/messages/DataMessageProcessor.kt" to "VernamInbox.open(",
  "app/src/main/java/org/thoughtcrime/securesms/messages/SyncMessageProcessor.kt" to "VernamInbox.openSent(",
  "app/src/main/java/org/thoughtcrime/securesms/messages/DataMessageProcessor.kt" to "VernamInbox.stubPadQuote(",
  "app/src/main/java/org/thoughtcrime/securesms/linkdevice/LinkDeviceRepository.kt" to "VernamUnlinkPromptActivity.onUnlinked(",
  "app/src/main/java/org/thoughtcrime/securesms/ApplicationContext.java" to "VernamInbox.registerUnlockRetry(",
  "app/src/main/java/org/thoughtcrime/securesms/notifications/v2/NotificationItem.kt" to "VernamInbox.notificationText(",
  "app/src/main/java/org/thoughtcrime/securesms/backup/v2/exporters/ChatItemArchiveExporter.kt" to "VernamExport.quoteBody(",
  "app/src/main/java/org/thoughtcrime/securesms/backup/FullBackupExporter.java" to "VernamExport.v1String(",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationFragment.kt" to "VernamOutgoing.blocksLinkPreviews(",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationFragment.kt" to "VernamAttachmentChoice.ask(",
  "app/src/main/java/org/thoughtcrime/securesms/backup/v2/exporters/ChatItemArchiveExporter.kt" to "VernamExport.body(",
  "app/src/main/java/org/thoughtcrime/securesms/database/MessageTable.kt" to "fun updateMessageBodyKeepType(",
  "app/src/main/java/org/thoughtcrime/securesms/components/ConversationItemFooter.java" to "VernamBadges.present(",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/v2/items/V2ConversationItemTextOnlyViewHolder.kt" to "VernamBadges.present(",
  "app/src/main/java/org/thoughtcrime/securesms/components/settings/conversation/individual/IndividualSettingsScreen.kt" to "PadSettingsRow(",
  "app/src/main/java/org/thoughtcrime/securesms/gcm/FcmUtil.java" to "VernamFcmPolicy.mayFetchFcmToken(",
  "app/src/main/java/org/thoughtcrime/securesms/ApplicationContext.java" to "VernamFcmPolicy.mayFetchFcmToken(",
  "app/src/main/java/org/thoughtcrime/securesms/jobs/FcmRefreshJob.java" to "VernamFcmPolicy.mayFetchFcmToken(",
  "app/src/main/AndroidManifest.xml" to "com.google.firebase.provider.FirebaseInitProvider",
  "app/src/main/java/org/thoughtcrime/securesms/util/AttachmentUtil.kt" to "VernamFiles.forceDownload(",
  "app/src/main/java/org/thoughtcrime/securesms/jobs/AttachmentDownloadJob.kt" to "VernamFiles.onDownloaded(",
  "app/src/main/java/org/thoughtcrime/securesms/jobs/IndividualSendJobV2.kt" to "VernamFiles.onSent(",
  "app/src/main/java/org/thoughtcrime/securesms/notifications/v2/NotificationItem.kt" to "VernamInbox.hidesMedia(",
  "app/src/main/java/org/thoughtcrime/securesms/attachments/AttachmentSaver.kt" to "VernamFiles.blocksSave(",
  "app/src/main/java/org/thoughtcrime/securesms/backup/FullBackupExporter.java" to "VernamExport.isPadMessageId(",
  "app/src/main/java/org/thoughtcrime/securesms/backup/v2/exporters/ChatItemArchiveExporter.kt" to "VernamExport.withoutPadFiles(",
  "app/src/main/java/org/thoughtcrime/securesms/backup/v2/BackupRepository.kt" to ".filterNot { chat.vernam.chat.VernamExport.isPadFile(it.attachmentId) } // VERNAM:",
  "app/src/main/java/org/thoughtcrime/securesms/backup/v2/BackupRepository.kt" to "getLocalArchivableAttachmentsForPlaintextExport().filterNot { chat.vernam.chat.VernamExport.isPadFile(",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/ConversationMessage.java" to "VernamTexts.displayBody(",
  "app/src/main/java/org/thoughtcrime/securesms/database/MessageTable.kt" to "VernamTexts.onScheduledSend(",
  "app/src/main/java/org/thoughtcrime/securesms/database/MessageTable.kt" to "DATE_SENT to vernamSentAt,",
  "app/src/main/java/org/thoughtcrime/securesms/keyvalue/BackupValues.kt" to "if (!chat.vernam.VernamFeatures.REMOTE_BACKUPS) return null // VERNAM:",
  "app/src/main/java/org/thoughtcrime/securesms/keyvalue/BackupValues.kt" to "if (value != null && !chat.vernam.VernamFeatures.REMOTE_BACKUPS) return // VERNAM:",
  "app/src/main/java/org/thoughtcrime/securesms/components/settings/app/backups/BackupsSettingsScreen.kt" to "if (chat.vernam.VernamFeatures.REMOTE_BACKUPS) when (backupsSettingsState.backupState) { // VERNAM:",
  "app/src/main/java/org/thoughtcrime/securesms/net/StandardUserAgentInterceptor.java" to "chat.vernam.VernamUserAgent.build(",
  "app/src/main/java/org/thoughtcrime/securesms/database/MessageTable.kt" to "VernamTexts.onDelete(messageId) // VERNAM: delete the pad text",
  "app/src/main/java/org/thoughtcrime/securesms/database/MessageTable.kt" to "VernamTexts.onDelete(messageId) // VERNAM: a remote delete",
  "feature/app-settings/src/main/java/org/signal/appsettings/help/HelpSettingsScreen.kt" to "R.string.vernam_help_based_on",
  "app/src/main/java/org/thoughtcrime/securesms/database/AttachmentTable.kt" to "VernamExport.archiveExclusion(\"\$TABLE_NAME.\$MESSAGE_ID\"",
  "app/src/main/java/org/thoughtcrime/securesms/database/AttachmentTable.kt" to "VernamExport.archiveExclusion(MESSAGE_ID, CONTENT_TYPE)",
  "app/src/main/java/org/thoughtcrime/securesms/jobs/UploadAttachmentToArchiveJob.kt" to "VernamExport.blocksArchive(",
  "app/src/main/java/org/thoughtcrime/securesms/jobs/CopyAttachmentToArchiveJob.kt" to "VernamExport.blocksArchive(",
  "app/src/main/java/org/thoughtcrime/securesms/jobs/ArchiveThumbnailUploadJob.kt" to "VernamExport.blocksArchive(",
  "app/src/main/java/org/thoughtcrime/securesms/sms/MessageSender.java" to "VernamAttachmentChoice.blocksPreUpload(",
  "app/src/main/java/org/thoughtcrime/securesms/sms/MessageSender.java" to "VernamOutgoing.stubPadQuote(",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/mutiselect/forward/MultiselectForwardFragment.kt" to "VernamMediaRoute.interceptForward(",
  "app/src/main/java/org/thoughtcrime/securesms/mediasend/v2/MediaSelectionRepository.kt" to "VernamMediaRoute.routeOf(",
  "app/src/main/java/org/thoughtcrime/securesms/sharing/MultiShareSender.java" to "VernamMediaRoute.refusesMultiShare(",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationFragment.kt" to "VernamAttachmentChoice.blocksStoppedPad(",
  "app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationFragment.kt" to "VernamAttachmentChoice.blocksTooLongText(",
  // Push (VERNAM.md, Push): start, websocket fallback, FCM token and wake, the settings row, the UnifiedPush receiver.
  "app/src/main/java/org/thoughtcrime/securesms/ApplicationContext.java" to "chat.vernam.push.VernamPushManager::onAppStart",
  "app/src/main/java/org/thoughtcrime/securesms/keyvalue/SettingsValues.kt" to "SignalStore.account.fcmEnabled || chat.vernam.push.VernamPushManager.isActive()",
  "app/src/main/java/org/thoughtcrime/securesms/gcm/FcmReceiveService.java" to "chat.vernam.push.VernamPushManager.onWake(",
  "app/src/main/java/org/thoughtcrime/securesms/gcm/FcmReceiveService.java" to "chat.vernam.push.VernamPushManager.onFcmToken()",
  "feature/app-settings/src/main/java/org/signal/appsettings/notifications/NotificationsSettingsScreen.kt" to "item { VernamPushRow() }",
  "app/src/main/AndroidManifest.xml" to "chat.vernam.push.VernamUnifiedPushReceiver",
)
val checkVernamHooks = tasks.register("checkVernamHooks") {
  val root = rootProject.layout.projectDirectory.asFile
  val hooks = vernamHooks
  hooks.map { it.first }.distinct().forEach { inputs.file(root.resolve(it)) }
  doLast {
    val lost = hooks.filter { (path, needle) -> !root.resolve(path).readText().contains(needle) }
    if (lost.isNotEmpty()) {
      throw GradleException("VERNAM: hooks lost (an upstream merge?): $lost. Restore them; see vernam/README.md.")
    }
  }
}

// Signal's Firebase sender (project 312334754206) belongs to Signal's package. This fork must never
// ask it for a token or upload one to Signal (VERNAM.md, "Push"). Upstream keeps the sender id in
// app/src/main/res/values/firebase_messaging.xml, which this fork deletes; an upstream merge that
// brings it back, anywhere in the app's resources or manifests, fails here.
val signalFcmSender = "312334754206"
val checkVernamNoSignalFcm = tasks.register("checkVernamNoSignalFcm") {
  val appSrc = rootProject.layout.projectDirectory.dir("app/src").asFile
  val sender = signalFcmSender
  // No declared inputs: it runs on every build (a walk over app/src XML takes a second or two).
  doLast {
    val hits = appSrc.walkTopDown()
      .filter { it.isFile && (it.extension == "xml" || it.name == "google-services.json") }
      .filter { it.readText().contains(sender) }
      .map { it.relativeTo(appSrc).path }
      .toList()
    if (hits.isNotEmpty()) {
      throw GradleException("VERNAM: Signal's FCM sender $sender is back in $hits. Delete it; see VERNAM.md, Push.")
    }
  }
}
tasks.named("preBuild") { dependsOn(checkVernamNative, checkVernamHooks, checkVernamNoSignalFcm) }

dependencies {
  // UniFFI's Kotlin bindings call the native library through JNA. The @aar carries
  // libjnidispatch.so for each ABI. Dual-licensed Apache-2.0 / LGPL-2.1-or-later.
  // The checksum is in gradle/verification-metadata.xml.
  implementation("net.java.dev.jna:jna:5.18.1@aar")

  // The SPEC-v0 section 3 carrier maps Signal's Wire DataMessage (chat.vernam.carrier).
  implementation(project(":lib:libsignal-service"))
}
