package com.x.feature.wechat

import com.x.compat.PreparedForward
import com.x.compat.PreparedImage

/** 交给微信原生转发页的内容与实况关联参数。 */
internal object SnsForwardPlan {
    enum class Kind { TEXT, IMAGES, LIVE_PHOTO, VIDEO }
    data class Segment(val kind: Kind, val extras: Map<String, Any>)

    fun create(text: String, prepared: PreparedForward): List<Segment> {
        require(prepared.images.isEmpty() || prepared.video.isBlank()) { "图片和视频不能混合转发" }
        prepared.images.forEach { image ->
            require(image.imagePath.isNotBlank()) { "图片文件未准备完成" }
            require(image.liveVideoPath.isBlank() || image.isLivePhoto && image.width > 0 &&
                    image.height > 0 && image.sizeBytes > 0L) { "实况图片视频不完整，不会降为普通图片" }
        }
        return buildList {
            if (text.isNotBlank()) add(segment(Kind.TEXT, 4, mapOf("Retr_Msg_content" to text)))
            if (prepared.images.any { it.isLivePhoto }) {
                prepared.images.forEach { image -> add(imageSegment(listOf(image))) }
            } else if (prepared.images.isNotEmpty()) {
                add(imageSegment(prepared.images))
            }
            if (prepared.video.isNotBlank()) add(segment(Kind.VIDEO, 1, linkedMapOf<String, Any>(
                    "Retr_File_Name" to prepared.video,
                    "Retr_Msg_thumb_path" to prepared.videoThumb,
                    "Retr_Scene" to 1
            ).apply {
                if (prepared.videoDurationMs > 0L) {
                    put("Retr_length", (prepared.videoDurationMs / 1000L).toInt().coerceAtLeast(1))
                }
            }))
        }.also { require(it.isNotEmpty()) { "没有可转发的内容" } }
    }

    private fun imageSegment(images: List<PreparedImage>): Segment {
        val first = images.first()
        val extras = linkedMapOf<String, Any>("Retr_File_Name" to first.imagePath)
        if (first.isLivePhoto) {
            extras["Retr_Live_Video_Path"] = first.liveVideoPath
            extras["Retr_Live_Duration"] = first.durationMs
            extras["Retr_Live_Size"] = first.sizeBytes
        } else if (images.size > 1) {
            extras["Retr_File_Path_List"] = ArrayList(images.map { it.imagePath })
        }
        return segment(if (first.isLivePhoto) Kind.LIVE_PHOTO else Kind.IMAGES, 0, extras)
    }

    private fun segment(kind: Kind, type: Int, extras: Map<String, Any>): Segment = Segment(kind,
            linkedMapOf<String, Any>(
                    "Retr_MsgQuickShare" to false,
                    "Retr_Msg_Type" to type,
                    "Edit_Mode_Sigle_Msg" to true,
                    "Retr_Compress_Type" to 0,
                    "Retr_MsgFromScene" to 2,
                    "Retr_go_to_chattingUI" to false,
                    "Retr_start_where_you_are" to true
            ).apply { putAll(extras) })
}
