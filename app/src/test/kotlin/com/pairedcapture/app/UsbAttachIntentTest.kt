package com.pairedcapture.app

import android.hardware.usb.UsbManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbAttachIntentTest {
    @Test fun launcherOpenIsReportedAsSkippedRatherThanUsbDetectionFailure() {
        val check = UsbAttachIntentDetector.inspect(null, null, null, null)
        assertEquals(UsbAttachIntentStatus.NOT_USB_ATTACH_LAUNCH, check.status)
        assertTrue(check.asPreflightCheck().skipped)
    }

    @Test fun matchingE8AttachIntentPassesAndIncludesDeviceIdentity() {
        val check = UsbAttachIntentDetector.inspect(UsbManager.ACTION_USB_DEVICE_ATTACHED,
            2002, FLIR_E8_USB_VENDOR_ID, FLIR_E8_USB_PRODUCT_ID)
        assertEquals(UsbAttachIntentStatus.MATCHED_E8, check.status)
        assertTrue(check.asPreflightCheck().passed)
        assertTrue(check.asPreflightCheck().detail.contains("deviceId=2002"))
        assertTrue(check.asPreflightCheck().detail.contains("VID=0x09CB PID=0x1007"))
    }

    @Test fun missingOrDifferentUsbDeviceIsVisibleAsPreflightFailure() {
        val missing = UsbAttachIntentDetector.inspect(UsbManager.ACTION_USB_DEVICE_ATTACHED, null, null, null)
        assertEquals(UsbAttachIntentStatus.DEVICE_MISSING, missing.status)
        assertFalse(missing.asPreflightCheck().passed)

        val different = UsbAttachIntentDetector.inspect(UsbManager.ACTION_USB_DEVICE_ATTACHED,
            9, 0x1234, 0x5678)
        assertEquals(UsbAttachIntentStatus.DEVICE_MISMATCH, different.status)
        assertFalse(different.asPreflightCheck().passed)
        assertTrue(different.asPreflightCheck().detail.contains("expected observed FLIR E8"))
    }
}
