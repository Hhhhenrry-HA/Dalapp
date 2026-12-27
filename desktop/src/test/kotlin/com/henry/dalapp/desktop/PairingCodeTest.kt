package com.henry.dalapp.desktop

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.henry.dalapp.host.LanInvite
import com.henry.dalapp.host.LocalPairing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID
import javax.swing.SwingUtilities

class PairingCodeTest {
    @Test fun `first scan follows a changed route and reconnects after a gap without renewing expired codes`() = SwingUtilities.invokeAndWait {
        val page = PairingPage()
        val first = LanInvite("192.168.1.120", 45678, UUID.randomUUID().toString(), "cf".repeat(32), UUID.randomUUID().toString())
        val next = first.copy(address = "10.0.0.12", code = UUID.randomUUID().toString())
        fun available(invite: LanInvite) = LocalPairing(false, listOf(invite.address))
        fun issued(invite: LanInvite) = LocalPairing(false, listOf(invite.address), invite.encode(), 119)
        assertEquals(first.address, page.issueAddress(available(first)))
        page.display(issued(first))
        assertEquals(first.code, page.displayedCode)
        assertNull(page.issueAddress(issued(first)))
        assertEquals(next.address, page.issueAddress(available(next)))
        page.display(issued(next))
        assertEquals(next.code, page.displayedCode)
        page.display(LocalPairing(false))
        assertNull(page.displayedCode)
        assertNull(page.issueAddress(LocalPairing(false)))
        assertEquals(next.address, page.issueAddress(available(next)))
        page.display(issued(next))
        assertNull(page.issueAddress(available(next)))
        page.display(available(next))
        assertNull(page.displayedCode)
        assertNull(page.issueAddress(available(next)))
        page.requestRefresh()
        assertEquals(next.address, page.issueAddress(available(next)))
        page.display(LocalPairing(true))
        assertNull(page.issueAddress(LocalPairing(true, listOf(next.address))))
        assertEquals(next.address, page.issueAddress(available(next)))
    }

    @Test fun `other-device mode dismisses only the visible code even if refresh was pending`() = SwingUtilities.invokeAndWait {
        val page = PairingPage()
        val invite = LanInvite("192.168.1.120", 45678, UUID.randomUUID().toString(), "cf".repeat(32), UUID.randomUUID().toString())
        val active = LocalPairing(false, listOf(invite.address), invite.encode(), 119)
        assertNull(page.issueAddress(active))
        page.display(active)
        page.requestRefresh()
        assertEquals(invite.address, page.issueAddress(active))
        page.usageRequested = true
        assertEquals(invite.code, page.displayedCode)
        assertNull(page.issueAddress(active))
    }

    @Test fun `window QR decodes with the phone reader without network or a clipboard`() {
        val invite = LanInvite("192.168.254.250", 45678, UUID.randomUUID().toString(), "cf".repeat(32), UUID.randomUUID().toString())
        val image = pairingCode(invite.encode())
        val data = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        val pixels = RGBLuminanceSource(image.width, image.height, data)
        val scan = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(pixels)))
        assertEquals(invite, LanInvite.parse(scan.text))
    }
}
