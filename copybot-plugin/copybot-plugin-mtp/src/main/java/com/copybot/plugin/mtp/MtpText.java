package com.copybot.plugin.mtp;

import com.copybot.plugin.api.definition.IPlugin;
import com.copybot.resources.CombinedResourceBundle;

import java.util.Arrays;

/** The texts of the MTP plugin. */
public final class MtpText {

    private MtpText() {
    }

    /** A localised message of the plugin; its key and arguments when the action has no plugin (built by hand). */
    public static String message(IPlugin plugin, String key, Object... args) {
        CombinedResourceBundle bundle = plugin == null ? null : plugin.getResourceBundle();
        if (bundle == null) {
            return key + Arrays.toString(args);
        }
        String fullKey = "plugin.mtp." + key;
        return args.length == 0 ? bundle.getString(fullKey) : bundle.getString(fullKey, args);
    }
}
