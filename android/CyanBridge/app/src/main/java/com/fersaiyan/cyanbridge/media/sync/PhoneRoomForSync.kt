package com.fersaiyan.cyanbridge.media.sync

import com.fersaiyan.cyanbridge.shared.glasses.MediaSyncRoom
import java.io.File

/** Whether the phone has room for one more file ([MediaSyncRoom]). Reading the free space needs no permission. */
internal object PhoneRoomForSync {
    fun hasRoom(directory: File, type: VendorMediaType): Boolean =
        MediaSyncRoom.isEnough(directory.usableSpace, isVideo = type == VendorMediaType.VIDEO)
}
