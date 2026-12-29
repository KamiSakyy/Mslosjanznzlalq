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
            "                                /* Official Telegram classifies round notes only as video/mp4. The payload stays untouched. */\n"
            "                                if (videoEditedInfo != null && videoEditedInfo.roundVideo && info.isVideo && !videoEditedInfo.needConvert()) document.mime_type = \"video/mp4\";\n"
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
            "                                        int sourceWidth = attributeVideo.w;\n"
            "                                        int sourceHeight = attributeVideo.h;\n"
            "                                        videoEditedInfo.originalWidth = sourceWidth;\n"
            "                                        videoEditedInfo.originalHeight = sourceHeight;\n"
            "                                        int noteWidth = sourceWidth;\n"
            "                                        int noteHeight = sourceHeight;\n"
            "                                        if (videoEditedInfo.rotationValue == 90 || videoEditedInfo.rotationValue == 270) {\n"
            "                                            int swap = noteWidth; noteWidth = noteHeight; noteHeight = swap;\n"
            "                                        }\n"
            "                                        int maxSide = Math.max(noteWidth, noteHeight);\n"
            "                                        if (maxSide > 1280) {\n"
            "                                            float scale = 1280.0f / maxSide;\n"
            "                                            noteWidth = Math.max(1, Math.round(noteWidth * scale));\n"
            "                                            noteHeight = Math.max(1, Math.round(noteHeight * scale));\n"
            "                                        }\n"
            "                                        /* Telegram Android ignores round_message when either declared dimension exceeds 1280. */\n"
            "                                        attributeVideo.w = noteWidth;\n"
            "                                        attributeVideo.h = noteHeight;\n"
            "                                        videoEditedInfo.resultWidth = noteWidth;\n"
            "                                        videoEditedInfo.resultHeight = noteHeight;\n"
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

        normalize_anchor = (
            "                            if (cover == null) {\n"
            "                                cover = ImageLoader.fileToSize(info.coverPath, false);\n"
            "                            }\n"
        )
        normalize_patch = (
            "                            /* KAMIGRAM_ROUND_NOTE_CLASSIFIER_R141: normalize cache hits too. */\n"
            "                            if (videoEditedInfo != null && videoEditedInfo.roundVideo && info.isVideo && document != null) {\n"
            "                                document.mime_type = \"video/mp4\";\n"
            "                                for (TLRPC.DocumentAttribute item : document.attributes) {\n"
            "                                    if (item instanceof TLRPC.TL_documentAttributeVideo) {\n"
            "                                        TLRPC.TL_documentAttributeVideo noteAttribute = (TLRPC.TL_documentAttributeVideo) item;\n"
            "                                        noteAttribute.round_message = true;\n"
            "                                        int noteWidth = noteAttribute.w;\n"
            "                                        int noteHeight = noteAttribute.h;\n"
            "                                        if (noteWidth <= 0 || noteHeight <= 0) {\n"
            "                                            noteWidth = 360;\n"
            "                                            noteHeight = 360;\n"
            "                                        } else {\n"
            "                                            int maxSide = Math.max(noteWidth, noteHeight);\n"
            "                                            if (maxSide > 1280) {\n"
            "                                                float scale = 1280.0f / maxSide;\n"
            "                                                noteWidth = Math.max(1, Math.round(noteWidth * scale));\n"
            "                                                noteHeight = Math.max(1, Math.round(noteHeight * scale));\n"
            "                                            }\n"
            "                                        }\n"
            "                                        noteAttribute.w = noteWidth;\n"
            "                                        noteAttribute.h = noteHeight;\n"
            "                                        videoEditedInfo.resultWidth = noteWidth;\n"
            "                                        videoEditedInfo.resultHeight = noteHeight;\n"
            "                                        if (noteAttribute.duration > 0) {\n"
            "                                            videoEditedInfo.estimatedDuration = Math.max(1L, Math.round(noteAttribute.duration * 1000.0));\n"
            "                                            videoEditedInfo.originalDuration = videoEditedInfo.estimatedDuration;\n"
            "                                        }\n"
            "                                        videoEditedInfo.estimatedSize = temp.exists() ? temp.length() : new File(info.path).length();\n"
            "                                        break;\n"
            "                                    }\n"
            "                                }\n"
            "                            }\n"
            "                            if (cover == null) {\n"
            "                                cover = ImageLoader.fileToSize(info.coverPath, false);\n"
            "                            }\n"
        )
        send = replace_once(send, normalize_anchor, normalize_patch, "R141: cached video-note metadata anchor not found")
        with io.open(send_path, "w", encoding="utf-8", newline="") as handle:
            handle.write(send)

    print("R140: gallery videos use Telegram round_message=true and upload the original file")


if __name__ == "__main__":
    main()
