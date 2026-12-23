package dev.kinetrace

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.provider.MediaStore

internal fun Context.saveActionPhoto(photo: Bitmap) {
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME,"KineTrace-${System.currentTimeMillis()}.png")
        put(MediaStore.MediaColumns.RELATIVE_PATH,"Pictures/KineTrace")
        put(MediaStore.MediaColumns.MIME_TYPE,"image/png")
        put(MediaStore.MediaColumns.IS_PENDING,1)
    }
    val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values))
    try {
        checkNotNull(contentResolver.openOutputStream(uri)).use {
            check(photo.compress(Bitmap.CompressFormat.PNG,100,it))
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING,0)
        check(contentResolver.update(uri,values,null,null) == 1)
    } catch (error: Exception) {
        contentResolver.delete(uri,null,null)
        throw error
    }
}
