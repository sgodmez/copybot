package com.copybot.engine.cleanup;

import com.copybot.engine.Plan;
import com.copybot.engine.pipeline.ItemStatus;
import com.copybot.engine.pipeline.WorkItemExecution;

import java.util.Collection;
import java.util.Set;

/**
 * What the plan shows of the source cleanup (spec delete-source-by-age §7, §8), the same for the command line and the
 * desktop: "12 sources will be deleted, including 3 never copied".
 *
 * @param planned     the items whose source the cleanup plans to delete
 * @param neverCopied among them, the ones of "allAfter" this run does not copy (skipped, ignored, filtered)
 */
public record CleanupForecast(long planned, long neverCopied) {

    /**
     * @param items every execution of the plan
     */
    public static CleanupForecast of(Collection<WorkItemExecution> items) {
        Set<String> kept = CleanupPass.keptLocations(items);
        long planned = 0;
        long never = 0;
        for (WorkItemExecution item : items) {
            if (isPlanned(item, kept)) {
                planned++;
                if (item.getCleanupPlanned() == WorkItemExecution.CleanupPlanned.ALL
                        && !Plan.Counts.isSelected(item.getStatus())) {
                    never++;
                }
            }
        }
        return new CleanupForecast(planned, never);
    }

    /**
     * Whether the cleanup still plans to delete the source of this item: planned, and not kept by an error of the run,
     * its own or the one of another execution of the same source (a twin, a fork), as the engine keeps it.
     *
     * @param kept {@link CleanupPass#keptLocations} of the plan
     */
    public static boolean isPlanned(WorkItemExecution item, Set<String> kept) {
        return item.getCleanupPlanned() != WorkItemExecution.CleanupPlanned.NONE
                && item.getStatus() != ItemStatus.ERROR
                && !kept.contains(CleanupRules.location(item.getListedItem()));
    }
}
