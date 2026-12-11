package org.jenkinsci.plugins.workflow.support.steps.build;

import hudson.AbortException;
import hudson.Extension;
import hudson.console.ModelHyperlinkNote;
import hudson.model.Cause;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.util.Timer;
import org.jenkinsci.plugins.workflow.actions.WarningAction;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException;
import org.jenkinsci.plugins.workflow.steps.StepContext;

@Extension
public class BuildTriggerListener extends RunListener<Run<?,?>>{

    private static final Logger LOGGER = Logger.getLogger(BuildTriggerListener.class.getName());

    @Override
    public void onStarted(Run<?, ?> run, TaskListener listener) {
        for (BuildTriggerAction.Trigger trigger : BuildTriggerAction.triggersFor(run)) {
            StepContext stepContext = trigger.context;
            if (stepContext != null && stepContext.isReady()) {
                LOGGER.log(Level.FINE, "started building {0} from #{1} in {2}", new Object[] {run, run.getQueueId(), stepContext});
                try {
                    TaskListener taskListener = stepContext.get(TaskListener.class);
                    // encodeTo(Run) calls getDisplayName, which does not include the project name.
                    taskListener.getLogger().println("Starting building: " + ModelHyperlinkNote.encodeTo("/" + run.getUrl(), run.getFullDisplayName()));
                    if (trigger.waitForStart) {
                        stepContext.onSuccess(new RunWrapper(run, false));
                    }
                } catch (Exception e) {
                    LOGGER.log(Level.WARNING, null, e);
                }
            } else {
                LOGGER.log(Level.FINE, "{0} unavailable in {1}", new Object[] {stepContext, run});
            }
        }
        Timer.get().submit(() -> updateDownstreamBuildAction(run));
    }

    @Override
    public void onFinalized(Run<?,?> run) {
        for (BuildTriggerAction.Trigger trigger : BuildTriggerAction.triggersFor(run)) {
            if (!trigger.waitForStart) {
                StepContext stepContext = trigger.context;
                LOGGER.log(Level.FINE, "completing {0} for {1}", new Object[] {run, stepContext});
                Result result = run.getResult();
                if (result == null) { /* probably impossible */
                    result = Result.FAILURE;
                }

                try {
                    FlowNode node = stepContext.get(FlowNode.class);
                    if (node != null && node.isActive()) {
                        stepContext.get(TaskListener.class).getLogger().println("Build " + ModelHyperlinkNote.encodeTo("/" + run.getUrl(), run.getFullDisplayName()) + " completed: " + result.toString());
                        if (trigger.propagate && result != Result.SUCCESS) {
                            node.addOrReplaceAction(new WarningAction(result));
                        }
                    } else {
                        // The upstream flow has already finished, for example because the build was
                        // interrupted and did not wait for this downstream build to clean up. There is
                        // no thread left to notify, so do not try to write to its log.
                        LOGGER.log(Level.FINE, "upstream step for {0} is no longer active, not notifying {1}", new Object[] {run, stepContext});
                    }
                }  catch (Exception e) {
                    LOGGER.log(Level.WARNING, null, e);
                }

                if (!trigger.propagate || result == Result.SUCCESS) {
                    if (trigger.interruption == null) {
                        stepContext.onSuccess(new RunWrapper(run, false));
                    } else {
                        stepContext.onFailure(trigger.interruption);
                    }
                } else {
                    stepContext.onFailure(new FlowInterruptedException(result, false, new DownstreamFailureCause(run)));
                }
            }
        }
        run.removeActions(BuildTriggerAction.class);
    }

    @Override
    public void onDeleted(final Run<?,?> run) {
        for (final BuildTriggerAction.Trigger trigger : BuildTriggerAction.triggersFor(run)) {
            Timer.get().submit(() -> {
                if (trigger.context.isReady()) {
                    trigger.context.onFailure(new AbortException(run.getFullDisplayName() + " was deleted"));
                }
            });
        }
    }

    private void updateDownstreamBuildAction(Run<?, ?> downstream) {
        for (Cause cause : downstream.getCauses()) {
            if (cause instanceof BuildUpstreamCause) {
                BuildUpstreamCause buildUpstreamCause = (BuildUpstreamCause) cause;
                Run<?, ?> upstream = buildUpstreamCause.getUpstreamRun();
                if (upstream instanceof FlowExecutionOwner.Executable) {
                    String flowNodeId = buildUpstreamCause.getNodeId();
                    DownstreamBuildAction.getOrCreate(upstream, flowNodeId, downstream.getParent()).setBuild(downstream);
                    try {
                        upstream.save();
                    } catch (IOException e) {
                        LOGGER.log(Level.FINE, e, () -> "Unable to update DownstreamBuildAction for " + upstream + " node " + buildUpstreamCause.getNodeId());
                    }
                }
            }
        }
    }
}
