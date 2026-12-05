package com.copybot.plugin.mtp.actions;

import com.copybot.plugin.api.config.DefaultValue;
import com.copybot.plugin.api.config.Required;

import java.util.List;

/**
 * The "actionConfig" of mtp.read (spec mtp-input §4).
 *
 * @param device    the device: its "manufacturer model", model, friendly name or serial number, case-insensitive;
 *                  absent or blank: the only device plugged in
 * @param folder    the folder in the device, '/' between the names as the Explorer shows them, starting with the
 *                  storage's name (optional when the device has one storage)
 * @param recursive the whole tree (default), or the first level only when false
 * @param include   globs relative to the folder, case-insensitive, as file.read's; absent or empty: every file
 * @param exclude   globs relative to the folder, case-insensitive; they win over include
 * @param minSize   the files smaller than this many bytes are left out; absent: none
 */
public record MtpReadConfig(
        String device,

        @Required
        String folder,

        @DefaultValue("true")
        Boolean recursive,

        List<String> include,

        List<String> exclude,

        Long minSize
) {
}
