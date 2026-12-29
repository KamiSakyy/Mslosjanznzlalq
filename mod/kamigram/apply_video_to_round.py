#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Send gallery videos as real Telegram video notes without transcoding."""
import io
import os
import sys

MARK = "KAMIGRAM_RAW_VIDEO_NOTE_R140"


def replace_once(source, old, new, error):
    if old not in source:
        raise SystemExit(error)
    return source.replace(old, new, 1)


def main():
    if len(sys.argv) != 2:
        raise SystemExit("usage: apply_video_to_round.py <TG_DIR>")

    java_root = os.path.join(sys.argv[1], "TMessagesProj/src/main/java/org/telegram")
    chat_path = os.path.join(java_root, "ui/ChatActivity.java")
    send_path = os.path.join(java_root, "messenger/SendMessagesHelper.java")
    if not os.path.isfile(chat_path) or not os.path.isfile(send_path):
        raise SystemExit("R140: Telegram send source files are missing")

    with io.open(chat_path, "r", encoding="utf-8") as handle:
        chat = handle.read()
    if MARK not in chat:
        anchor = (
            "    public void didSelectPhotos(ArrayList<SendMessagesHelper.SendingMediaInfo> photos, boolean notify, int scheduleDate, int scheduleRepeatPeriod, long payStars) {\n"
            "        fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);\n"
        )
        patch = (
            "    public void didSelectPhotos(ArrayList<SendMessagesHelper.SendingMediaInfo> photos, boolean notify, int scheduleDate, int scheduleRepeatPeriod, long payStars) {\n"
            "        /* " + MARK + ": raw upload + Telegram's round_message document attribute; no editor/converter. */\n"
            "        if (photos == null || photos.isEmpty()) return;\n"
            "        boolean rawRoundVideoSelection = false;\n"
            "        for (SendMessagesHelper.SendingMediaInfo selected : photos) {\n"
            "            if (selected == null || !selected.isVideo || (selected.isLivePhoto && selected.discardLivePhoto)) continue;\n"
            "            if (selected.path == null && selected.uri != null) {\n"
            "                ArrayList<SendMessagesHelper.SendingMediaInfo> one = new ArrayList<>();\n"
            "                one.add(selected);\n"
            "                ArrayList<MediaController.PhotoEntry> staged = createEntriesFromMedia(one, isSecretChat(), selected.caption);\n"
            "                if (!staged.isEmpty()) selected.path = staged.get(0).path;\n"
            "            }\n"
            "            if (selected.path == null) continue;\n"
            "            VideoEditedInfo rawNote = new VideoEditedInfo();\n"
            "            rawNote.roundVideo = true;\n"
            "            rawNote.startTime = -1;\n"
            "            rawNote.endTime = -1;\n"
            "            rawNote.originalPath = selected.path;\n"
            "            selected.videoEditedInfo = rawNote;\n"
            "            rawRoundVideoSelection = true;\n"
            "        }\n"
            "        fillEditingMediaWithCaption(photos.get(0).caption, photos.get(0).entities);\n"
        )
        chat = replace_once(chat, anchor, patch, "R140: didSelectPhotos anchor not found")

        normal_call = (
            "        SendMessagesHelper.prepareSendingMedia(getAccountInstance(), photos, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, true, false, editingMessageObject, notify, scheduleDate, scheduleRepeatPeriod, chatMode, photos.get(0).updateStickersOrder, null, getMessageChatSendParams(), 0, false, payStars, getSendMonoForumPeerId(), getSendMessageSuggestionParams());\n"
        )
        raw_call = (
            "        SendMessagesHelper.prepareSendingMedia(getAccountInstance(), photos, dialog_id, replyingMessageObject, getThreadMessage(), null, replyingQuote, !rawRoundVideoSelection, false, editingMessageObject, notify, scheduleDate, scheduleRepeatPeriod, chatMode, photos.get(0).updateStickersOrder, null, getMessageChatSendParams(), 0, false, payStars, getSendMonoForumPeerId(), getSendMessageSuggestionParams());\n"
        )
        chat = replace_once(chat, normal_call, raw_call, "R140: normal gallery send call not found")
        with io.open(chat_path, "w", encoding="utf-8", newline="") as handle:
            handle.write(chat)

    with io.open(send_path, "r", encoding="utf-8") as handle:
        send = handle.read()
    if "KAMIGRAM_RAW_ROUND_ATTRIBUTE_R140" not in send:
        send_anchor = (
            "                                document.attributes.add(attributeVideo);\n"
            "                                if (videoEditedInfo != null && (videoEditedInfo.needConvert() || !info.isVideo)) {\n"
        )
        send_patch = (
            "                                document.attributes.add(attributeVideo);\n"
            "                                /* KAMIGRAM_RAW_ROUND_ATTRIBUTE_R140: protocol flag, not a visual simulation. */\n"
            "                                attributeVideo.round_message = videoEditedInfo != null && videoEditedInfo.roundVideo;\n"
            "                                if (videoEditedInfo != null && (videoEditedInfo.needConvert() || !info.isVideo)) {\n"
        )
        send = replace_once(send, send_anchor, send_patch, "R140: prepareSendingMedia video attribute anchor not found")

        mime_anchor = (
            "                                if (info.videoEditedInfo != null && info.videoEditedInfo.isSticker) {\n"
            "                                    document.mime_type = \"video/webm\";\n"
            "                                } else {\n"
            "                                    document.mime_type = \"video/mp4\";\n"
            "                                }\n"
            "                                accountInstance.getUserConfig().saveConfig(false);\n"
        )
        mime_patch = (
            "                                if (info.videoEditedInfo != null && info.videoEditedInfo.isSticker) {\n"
            "                                    document.mime_type = \"video/webm\";\n"
            "                                } else {\n"
            "                                    document.mime_type = \"video/mp4\";\n"
            "                                }\n"
            "                                if (videoEditedInfo != null && videoEditedInfo.roundVideo && info.isVideo && !videoEditedInfo.needConvert()) {\n"
            "                                    String sourceMime = null;\n"
            "                                    try {\n"
            "                                        if (info.uri != null) sourceMime = ApplicationLoader.applicationContext.getContentResolver().getType(info.uri);\n"
            "                                        if (TextUtils.isEmpty(sourceMime) && info.path != null) {\n"
            "                                            String rawMimeExtension = MimeTypeMap.getFileExtensionFromUrl(info.path);\n"
            "                                            if (!TextUtils.isEmpty(rawMimeExtension)) sourceMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(rawMimeExtension.toLowerCase(Locale.US));\n"
            "                                        }\n"
            "                                    } catch (Throwable ignore) {}\n"
            "                                    if (!TextUtils.isEmpty(sourceMime) && sourceMime.startsWith(\"video/\")) document.mime_type = sourceMime;\n"
            "                                }\n"
            "                                accountInstance.getUserConfig().saveConfig(false);\n"
        )
        send = replace_once(send, mime_anchor, mime_patch, "R140: document mime anchor not found")

        metadata_anchor = (
            "                                } else {\n"
            "                                    if (temp.exists()) {\n"
            "                                        document.size = (int) temp.length();\n"
            "                                    }\n"
            "                                    fillVideoAttribute(info.path, attributeVideo, null);\n"
            "                                }\n"
        )
        metadata_patch = (
            "                                } else {\n"
            "                                    if (temp.exists()) {\n"
            "                                        document.size = (int) temp.length();\n"
            "                                    }\n"
            "                                    if (videoEditedInfo != null && videoEditedInfo.roundVideo && info.isVideo) {\n"
            "                                        fillVideoAttribute(info.path, attributeVideo, videoEditedInfo);\n"
            "                                        videoEditedInfo.originalWidth = attributeVideo.w;\n"
            "                                        videoEditedInfo.originalHeight = attributeVideo.h;\n"
            "                                        videoEditedInfo.resultWidth = attributeVideo.w;\n"
            "                                        videoEditedInfo.resultHeight = attributeVideo.h;\n"
            "                                        if (attributeVideo.duration > 0) {\n"
            "                                            videoEditedInfo.estimatedDuration = Math.max(1L, Math.round(attributeVideo.duration * 1000.0));\n"
            "                                            videoEditedInfo.originalDuration = videoEditedInfo.estimatedDuration;\n"
            "                                        }\n"
            "                                        videoEditedInfo.estimatedSize = temp.exists() ? temp.length() : new File(info.path).length();\n"
            "                                    } else {\n"
            "                                        fillVideoAttribute(info.path, attributeVideo, null);\n"
            "                                    }\n"
            "                                }\n"
        )
        send = replace_once(send, metadata_anchor, metadata_patch, "R140: raw video metadata anchor not found")
        with io.open(send_path, "w", encoding="utf-8", newline="") as handle:
            handle.write(send)

    print("R140: gallery videos use Telegram round_message=true and upload the original file")


if __name__ == "__main__":
    main()
