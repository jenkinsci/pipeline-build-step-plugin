package org.jenkinsci.plugins.workflow.support.steps.build;

import hudson.AbortException;
import hudson.Extension;
import hudson.console.ModelHyperlinkNote;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import jenkins.util.Timer;

import java.util.logging.Level;
import java.util.logging.Logger;
import org.jenkinsci.plugins.workflow.actions.WarningAction;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException;
import org.jenkinsci.plugins.workflow.steps.StepContext;

@Extension
public class WaitForBuildListener extends RunListener<Run<?,?>> {

    private static final Logger LOGGER = Logger.getLogger(WaitForBuildListener.class.getName());

    @Override
    public void onFinalized(Run<?,?> run) {
        for (WaitForBuildAction action : run.getActions(WaitForBuildAction.class)) {
            StepContext context = action.context;
            LOGGER.log(Level.FINE, "completing {0} for {1}", new Object[] {run, context});

            Result result = run.getResult();
            if (result == null) { /* probably impossible */
                result = Result.FAILURE;
            }
            try {
                FlowNode node = context.get(FlowNode.class);
                if (node != null && node.isActive()) {
                    context.get(TaskListener.class).getLogger().println("Build " + ModelHyperlinkNote.encodeTo("/" + run.getUrl(), run.getFullDisplayName()) + " completed: " + result.toString());
                    if (action.propagate && result.isWorseThan(Result.SUCCESS)) {
                        node.addOrReplaceAction(new WarningAction(result));
                    }
                } else {
                    // The upstream flow has already finished, for example because the build was
                    // interrupted and did not wait for this downstream build to clean up. There is
                    // no thread left to notify, so do not try to write to its log.
                    LOGGER.log(Level.FINE, "upstream step for {0} is no longer active, not notifying {1}", new Object[] {run, context});
                }
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, null, e);
            }

            if (!action.propagate || result == Result.SUCCESS) {
                context.onSuccess(new RunWrapper(run, false));
            } else {
                context.onFailure(new FlowInterruptedException(result, false, new DownstreamFailureCause(run)));
            }
        }
        run.removeActions(WaitForBuildAction.class);
    }

    @Override
    public void onDeleted(final Run<?,?> run) {
        for (WaitForBuildAction action : run.getActions(WaitForBuildAction.class)) {
            Timer.get().submit(() -> {
                if (action.context.isReady()) {
                    action.context.onFailure(new AbortException(run.getFullDisplayName() + " was deleted"));
                }
            });
        }
    }
}
