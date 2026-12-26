package com.tencent.qqnt.kernel.nativeinterface

open class ElementMetadata {
    @JvmField var elementType = 0
    @JvmField var ext: String? = "default"
}

class MsgElement : ElementMetadata() {
    @JvmField var textElement: TextElement? = null
    @JvmField var videoElement: VideoElement? = null
    @JvmField var picElement: PicElement? = null
    @JvmField var giphyElement: String? = null
    @JvmField var grayTipElement: GrayTipElement? = null
    @JvmField var dmFeedCardElement: ExtraElement? = null
}

class ExtraElement {
    @JvmField var value = ""
}

class GrayTipElement {
    @JvmField var revokeElement: String? = null
}

class TextElement {
    @JvmField var content = ""
}

enum class VideoCodecFormatType { H264, H265 }

class VideoElement {
    @JvmField var filePath = ""
    @JvmField var fileUuid = ""
    @JvmField var fileSize = 0L
    @JvmField var thumbPath: HashMap<Int, String>? = null
    @JvmField var importRichMediaContext: ByteArray? = null
    @JvmField var sourceVideoCodecFormat = VideoCodecFormatType.H264
    @JvmField var metadata: HashMap<Any?, Any?>? = null
}

class PicElement {
    @JvmField var picSubType = 0
    @JvmField var emojiWebUrl = ""
    @JvmField var summary = ""
}
