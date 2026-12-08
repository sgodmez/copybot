package com.copybot.plugin.mtp;

import com.copybot.plugin.api.action.ActionDefinition;
import com.copybot.plugin.api.action.IInAction;
import com.copybot.plugin.api.definition.AbstractPlugin;
import com.copybot.plugin.mtp.actions.MtpRead;

import java.util.List;

/**
 * A phone or a camera plugged in over USB (MTP), as an input (spec mtp-input): Windows only, through the Windows
 * Portable Devices API called with the JDK's foreign function access.
 */
public class MtpPlugin extends AbstractPlugin {

    @Override
    public String getPluginCode() {
        return "mtp";
    }

    @Override
    public List<ActionDefinition<? extends IInAction>> getInActions() {
        return List.of(new ActionDefinition<>("mtp.read", MtpRead.class));
    }
}
