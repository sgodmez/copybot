package com.copybot.engine.pipeline;

import com.google.gson.annotations.SerializedName;

/** What dates a file for {@code sourceCleanup.copiedAfter} (spec source cleanup §4). */
public enum CleanupAge {
    /** the modification date of the file (the default) */
    @SerializedName("file") FILE("file"),
    /** the day Copybot copied it */
    @SerializedName("copy") COPY("copy");

    private final String jsonName;

    CleanupAge(String jsonName) {
        this.jsonName = jsonName;
    }

    /** The name in the pipeline file. */
    public String jsonName() {
        return jsonName;
    }
}
