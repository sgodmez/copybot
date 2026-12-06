package com.copybot.engine.pipeline;

import com.copybot.engine.resume.ResumeMode;

/**
 * The optional {@code sourceCleanup} block of the pipeline: the deletion of the source files once they are old enough
 * (spec source cleanup §4). Each part is optional; absent: not applied.
 *
 * @param copiedAfter the files copied by Copybot, once old enough
 * @param allAfter    every listed file the copy cursor has passed, once old enough
 */
public record SourceCleanupConfig(CopiedAfter copiedAfter, AllAfter allAfter) {

    /** This block, or null when it is absent or configures no part (an empty block cleans nothing). */
    public static SourceCleanupConfig active(SourceCleanupConfig config) {
        return config == null || config.copiedAfter() == null && config.allAfter() == null ? null : config;
    }

    /**
     * @param days calendar days, at least 1
     * @param age  absent: {@link CleanupAge#FILE}
     */
    public record CopiedAfter(Integer days, CleanupAge age) {

        public CleanupAge effectiveAge() {
            return age == null ? CleanupAge.FILE : age;
        }
    }

    /**
     * @param days             calendar days, at least 1; always dated by the modification date of the file
     * @param untilResumePoint only up to the resume point (the copy cursor bounds the cleanup); absent: true with a
     *                         resume, false without ({@link #effectiveUntilResumePoint}); true without resume is
     *                         refused at load
     */
    public record AllAfter(Integer days, Boolean untilResumePoint) {

        /** Without {@code untilResumePoint}: the default of the pipeline's resume. */
        public AllAfter(Integer days) {
            this(days, null);
        }

        /**
         * Whether the copy cursor bounds the cleanup: {@code untilResumePoint} when set, else whether the pipeline
         * keeps a copy cursor (a resume whose mode is not none).
         */
        public boolean effectiveUntilResumePoint(ResumeMode resumeMode) {
            return untilResumePoint != null ? untilResumePoint : resumeMode != null && resumeMode != ResumeMode.NONE;
        }
    }
}
