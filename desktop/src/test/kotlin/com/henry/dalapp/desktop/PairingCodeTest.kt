package com.henry.dalapp.desktop

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.henry.dalapp.host.LanInvite
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

class PairingCodeTest {
    @Test fun `window QR decodes with the phone reader without network or a clipboard`() {
        val invite = LanInvite("192.168.254.250", 45678, UUID.randomUUID().toString(), "cf".repeat(32), UUID.randomUUID().toString())
        val image = pairingCode(invite.encode())
        val data = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        val pixels = RGBLuminanceSource(image.width, image.height, data)
        val scan = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(pixels)))
        assertEquals(invite, LanInvite.parse(scan.text))
    }
}
