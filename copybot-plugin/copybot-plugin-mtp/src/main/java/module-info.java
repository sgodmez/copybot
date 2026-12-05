import com.copybot.plugin.api.definition.IPlugin;
import com.copybot.plugin.mtp.MtpPlugin;

module com.copybot.plugin.mtp {
    requires com.copybot.engine;

    exports com.copybot.plugin.mtp;
    exports com.copybot.plugin.mtp.actions;
    exports com.copybot.plugin.mtp.device;

    opens com.copybot.plugin.mtp.i18n;
    // the configuration record is read by Gson
    opens com.copybot.plugin.mtp.actions;

    provides IPlugin with MtpPlugin;
}
