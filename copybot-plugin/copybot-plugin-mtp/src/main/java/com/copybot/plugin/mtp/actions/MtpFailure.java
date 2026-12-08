package com.copybot.plugin.mtp.actions;

import java.io.IOException;

/** A failure whose message is already the one for the user (localised): shown as is. */
final class MtpFailure extends IOException {

    MtpFailure(String message) {
        super(message);
    }
}
