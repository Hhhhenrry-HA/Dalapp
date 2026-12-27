package com.henry.dalapp.desktop

import com.sun.jna.Native
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import java.awt.GraphicsEnvironment
import java.awt.Image
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import kotlin.math.roundToInt

internal object DesktopIcon {
    private interface Shell : StdCallLibrary {
        fun SetCurrentProcessExplicitAppUserModelID(id: WString): Int
    }

    /** Match the Start menu shortcut before creating the first window, instead of grouping under Java. */
    fun identifyProcess() {
        val shell = Native.load("shell32", Shell::class.java)
        val result = shell.SetCurrentProcessExplicitAppUserModelID(WString(javaClass.packageName))
        if (result < 0) System.err.println("Dalapp taskbar identity unavailable (HRESULT $result).")
    }

    private val original by lazy {
        checkNotNull(ImageIO.read(checkNotNull(javaClass.getResource("icon.png"))))
    }

    // Windows asks for a small caption icon and a large task-switcher icon at the active display DPI.
    fun windowImages(): List<Image> {
        val screens = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
        val sizes = screens.flatMap { screen ->
            val scale = screen.defaultConfiguration.defaultTransform.scaleX
            listOf((16 * scale).roundToInt(), (32 * scale).roundToInt())
        }
        return sizes.distinct().map(::scaled) + original
    }

    fun scaled(size: Int): Image = ImageIcon(original.getScaledInstance(size, size, Image.SCALE_AREA_AVERAGING)).image
}
