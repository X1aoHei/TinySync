package com.tinysync.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight inline Material vector icons replacing the ~12-15 MB `material-icons-extended`
 * dependency with only the 7 icons actually used by TinySync.
 */
object AppIcons {

    private var _attachFile: ImageVector? = null
    val AttachFile: ImageVector
        get() = _attachFile ?: materialIcon("AttachFile") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(16.5f, 6.0f)
                verticalLineTo(17.5f)
                curveTo(16.5f, 19.71f, 14.71f, 21.5f, 12.5f, 21.5f)
                reflectiveCurveTo(8.5f, 19.71f, 8.5f, 17.5f)
                verticalLineTo(5.0f)
                curveTo(8.5f, 3.62f, 9.62f, 2.5f, 11.0f, 2.5f)
                reflectiveCurveTo(13.5f, 3.62f, 13.5f, 5.0f)
                verticalLineTo(15.5f)
                curveTo(13.5f, 16.05f, 13.05f, 16.5f, 12.5f, 16.5f)
                reflectiveCurveTo(11.5f, 16.05f, 11.5f, 15.5f)
                verticalLineTo(6.0f)
                horizontalLineTo(10.0f)
                verticalLineTo(15.5f)
                curveTo(10.0f, 16.88f, 11.12f, 18.0f, 12.5f, 18.0f)
                reflectiveCurveTo(15.0f, 16.88f, 15.0f, 15.5f)
                verticalLineTo(5.0f)
                curveTo(15.0f, 2.79f, 13.21f, 1.0f, 11.0f, 1.0f)
                reflectiveCurveTo(7.0f, 2.79f, 7.0f, 5.0f)
                verticalLineTo(17.5f)
                curveTo(7.0f, 20.54f, 9.46f, 23.0f, 12.5f, 23.0f)
                reflectiveCurveTo(18.0f, 20.54f, 18.0f, 17.5f)
                verticalLineTo(6.0f)
                horizontalLineTo(16.5f)
                close()
            }
        }.also { _attachFile = it }

    private var _contentCopy: ImageVector? = null
    val ContentCopy: ImageVector
        get() = _contentCopy ?: materialIcon("ContentCopy") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(16.0f, 1.0f)
                horizontalLineTo(4.0f)
                curveTo(2.9f, 1.0f, 2.0f, 1.9f, 2.0f, 3.0f)
                verticalLineTo(17.0f)
                horizontalLineTo(4.0f)
                verticalLineTo(3.0f)
                horizontalLineTo(16.0f)
                verticalLineTo(1.0f)
                close()
                moveTo(19.0f, 5.0f)
                horizontalLineTo(8.0f)
                curveTo(6.9f, 5.0f, 6.0f, 5.9f, 6.0f, 7.0f)
                verticalLineTo(21.0f)
                curveTo(6.0f, 22.1f, 6.9f, 23.0f, 8.0f, 23.0f)
                horizontalLineTo(19.0f)
                curveTo(20.1f, 23.0f, 21.0f, 22.1f, 21.0f, 21.0f)
                verticalLineTo(7.0f)
                curveTo(21.0f, 5.9f, 20.1f, 5.0f, 19.0f, 5.0f)
                close()
                moveTo(19.0f, 21.0f)
                horizontalLineTo(8.0f)
                verticalLineTo(7.0f)
                horizontalLineTo(19.0f)
                verticalLineTo(21.0f)
                close()
            }
        }.also { _contentCopy = it }

    private var _description: ImageVector? = null
    val Description: ImageVector
        get() = _description ?: materialIcon("Description") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(14.0f, 2.0f)
                horizontalLineTo(6.0f)
                curveTo(4.9f, 2.0f, 4.0f, 2.9f, 4.0f, 4.0f)
                verticalLineTo(20.0f)
                curveTo(4.0f, 21.1f, 4.89f, 22.0f, 5.99f, 22.0f)
                horizontalLineTo(18.0f)
                curveTo(19.1f, 22.0f, 20.0f, 21.1f, 20.0f, 20.0f)
                verticalLineTo(8.0f)
                lineTo(14.0f, 2.0f)
                close()
                moveTo(16.0f, 18.0f)
                horizontalLineTo(8.0f)
                verticalLineTo(16.0f)
                horizontalLineTo(16.0f)
                verticalLineTo(18.0f)
                close()
                moveTo(16.0f, 14.0f)
                horizontalLineTo(8.0f)
                verticalLineTo(12.0f)
                horizontalLineTo(16.0f)
                verticalLineTo(14.0f)
                close()
                moveTo(13.0f, 9.0f)
                verticalLineTo(3.5f)
                lineTo(18.5f, 9.0f)
                horizontalLineTo(13.0f)
                close()
            }
        }.also { _description = it }

    private var _download: ImageVector? = null
    val Download: ImageVector
        get() = _download ?: materialIcon("Download") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(5.0f, 20.0f)
                horizontalLineTo(19.0f)
                verticalLineTo(18.0f)
                horizontalLineTo(5.0f)
                verticalLineTo(20.0f)
                close()
                moveTo(19.0f, 9.0f)
                horizontalLineTo(15.0f)
                verticalLineTo(3.0f)
                horizontalLineTo(9.0f)
                verticalLineTo(9.0f)
                horizontalLineTo(5.0f)
                lineTo(12.0f, 16.0f)
                lineTo(19.0f, 9.0f)
                close()
            }
        }.also { _download = it }

    private var _image: ImageVector? = null
    val Image: ImageVector
        get() = _image ?: materialIcon("Image") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(21.0f, 19.0f)
                verticalLineTo(5.0f)
                curveTo(21.0f, 3.9f, 20.1f, 3.0f, 19.0f, 3.0f)
                horizontalLineTo(5.0f)
                curveTo(3.9f, 3.0f, 3.0f, 3.9f, 3.0f, 5.0f)
                verticalLineTo(19.0f)
                curveTo(3.0f, 20.1f, 3.9f, 21.0f, 5.0f, 21.0f)
                horizontalLineTo(19.0f)
                curveTo(20.1f, 21.0f, 21.0f, 20.1f, 21.0f, 19.0f)
                close()
                moveTo(8.5f, 13.5f)
                lineTo(11.0f, 16.51f)
                lineTo(14.5f, 12.0f)
                lineTo(19.0f, 18.0f)
                horizontalLineTo(5.0f)
                lineTo(8.5f, 13.5f)
                close()
            }
        }.also { _image = it }

    private var _link: ImageVector? = null
    val Link: ImageVector
        get() = _link ?: materialIcon("Link") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(3.9f, 12.0f)
                curveTo(3.9f, 10.29f, 5.29f, 8.9f, 7.0f, 8.9f)
                horizontalLineTo(11.0f)
                verticalLineTo(7.0f)
                horizontalLineTo(7.0f)
                curveTo(4.24f, 7.0f, 2.0f, 9.24f, 2.0f, 12.0f)
                reflectiveCurveTo(4.24f, 17.0f, 7.0f, 17.0f)
                horizontalLineTo(11.0f)
                verticalLineTo(15.1f)
                horizontalLineTo(7.0f)
                curveTo(5.29f, 15.1f, 3.9f, 13.71f, 3.9f, 12.0f)
                close()
                moveTo(8.0f, 13.0f)
                horizontalLineTo(16.0f)
                verticalLineTo(11.0f)
                horizontalLineTo(8.0f)
                verticalLineTo(13.0f)
                close()
                moveTo(17.0f, 7.0f)
                horizontalLineTo(13.0f)
                verticalLineTo(8.9f)
                horizontalLineTo(17.0f)
                curveTo(18.71f, 8.9f, 20.1f, 10.29f, 20.1f, 12.0f)
                reflectiveCurveTo(18.71f, 15.1f, 17.0f, 15.1f)
                horizontalLineTo(13.0f)
                verticalLineTo(17.0f)
                horizontalLineTo(17.0f)
                curveTo(19.76f, 17.0f, 22.0f, 14.76f, 22.0f, 12.0f)
                reflectiveCurveTo(19.76f, 7.0f, 17.0f, 7.0f)
                close()
            }
        }.also { _link = it }

    private var _qrCodeScanner: ImageVector? = null
    val QrCodeScanner: ImageVector
        get() = _qrCodeScanner ?: materialIcon("QrCodeScanner") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(9.5f, 6.5f)
                verticalLineTo(9.5f)
                horizontalLineTo(6.5f)
                verticalLineTo(6.5f)
                horizontalLineTo(9.5f)
                moveTo(11.0f, 5.0f)
                horizontalLineTo(5.0f)
                verticalLineTo(11.0f)
                horizontalLineTo(11.0f)
                verticalLineTo(5.0f)
                close()
                moveTo(9.5f, 14.5f)
                verticalLineTo(17.5f)
                horizontalLineTo(6.5f)
                verticalLineTo(14.5f)
                horizontalLineTo(9.5f)
                moveTo(11.0f, 13.0f)
                horizontalLineTo(5.0f)
                verticalLineTo(19.0f)
                horizontalLineTo(11.0f)
                verticalLineTo(13.0f)
                close()
                moveTo(17.5f, 6.5f)
                verticalLineTo(9.5f)
                horizontalLineTo(14.5f)
                verticalLineTo(6.5f)
                horizontalLineTo(17.5f)
                moveTo(19.0f, 5.0f)
                horizontalLineTo(13.0f)
                verticalLineTo(11.0f)
                horizontalLineTo(19.0f)
                verticalLineTo(5.0f)
                close()
                moveTo(13.0f, 13.0f)
                horizontalLineTo(14.5f)
                verticalLineTo(14.5f)
                horizontalLineTo(13.0f)
                verticalLineTo(13.0f)
                close()
                moveTo(14.5f, 14.5f)
                horizontalLineTo(16.0f)
                verticalLineTo(16.0f)
                horizontalLineTo(14.5f)
                verticalLineTo(14.5f)
                close()
                moveTo(16.0f, 13.0f)
                horizontalLineTo(17.5f)
                verticalLineTo(14.5f)
                horizontalLineTo(16.0f)
                verticalLineTo(13.0f)
                close()
                moveTo(13.0f, 16.0f)
                horizontalLineTo(14.5f)
                verticalLineTo(17.5f)
                horizontalLineTo(13.0f)
                verticalLineTo(16.0f)
                close()
                moveTo(14.5f, 17.5f)
                horizontalLineTo(16.0f)
                verticalLineTo(19.0f)
                horizontalLineTo(14.5f)
                verticalLineTo(17.5f)
                close()
                moveTo(16.0f, 16.0f)
                horizontalLineTo(17.5f)
                verticalLineTo(17.5f)
                horizontalLineTo(16.0f)
                verticalLineTo(16.0f)
                close()
                moveTo(17.5f, 14.5f)
                horizontalLineTo(19.0f)
                verticalLineTo(16.0f)
                horizontalLineTo(17.5f)
                verticalLineTo(14.5f)
                close()
                moveTo(17.5f, 17.5f)
                horizontalLineTo(19.0f)
                verticalLineTo(19.0f)
                horizontalLineTo(17.5f)
                verticalLineTo(17.5f)
                close()
                moveTo(22.0f, 7.0f)
                horizontalLineTo(20.0f)
                verticalLineTo(4.0f)
                horizontalLineTo(17.0f)
                verticalLineTo(2.0f)
                horizontalLineTo(22.0f)
                verticalLineTo(7.0f)
                close()
                moveTo(22.0f, 22.0f)
                verticalLineTo(17.0f)
                horizontalLineTo(20.0f)
                verticalLineTo(20.0f)
                horizontalLineTo(17.0f)
                verticalLineTo(22.0f)
                horizontalLineTo(22.0f)
                close()
                moveTo(2.0f, 22.0f)
                horizontalLineTo(7.0f)
                verticalLineTo(20.0f)
                horizontalLineTo(4.0f)
                verticalLineTo(17.0f)
                horizontalLineTo(2.0f)
                verticalLineTo(22.0f)
                close()
                moveTo(2.0f, 2.0f)
                verticalLineTo(7.0f)
                horizontalLineTo(4.0f)
                verticalLineTo(4.0f)
                horizontalLineTo(7.0f)
                verticalLineTo(2.0f)
                horizontalLineTo(2.0f)
                close()
            }
        }.also { _qrCodeScanner = it }

    private inline fun materialIcon(
        name: String,
        block: ImageVector.Builder.() -> ImageVector.Builder,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).block().build()
}
