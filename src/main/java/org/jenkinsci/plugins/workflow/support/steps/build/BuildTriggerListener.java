package org.jenkinsci.plugins.workflow.support.steps.build;

import hudson.AbortException;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.console.ModelHyperlinkNote;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Cause;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.Timer;
import org.jenkinsci.plugins.workflow.actions.WarningAction;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

@Extension
public class BuildTriggerListener extends RunListener<Run<?,?>>{

    private static final Logger LOGGER = Logger.getLogger(BuildTriggerListener.class.getName());

    /**
     * A transient failure to instantiate an extension can leave the cached listener list incomplete.
     * Check before Pipelines resume, since a downstream build may finish before the upstream step resumes.
     * Also check before scheduling a new build in case the listener was still unavailable at startup.
     */
    @Initializer(after = InitMilestone.JOB_CONFIG_ADAPTED, fatal = false)
    @Restricted(NoExternalUse.class)
    @SuppressWarnings("deprecation") // No API for refreshing a single entry in a loaded extension list.
    public static void ensureRegistered() {
        var listeners = RunListener.all();
        if (listeners.get(BuildTriggerListener.class) != null) {
            return;
        }
        BuildTriggerListener listener;
        try {
            // Repeat discovery as a RunListener so Jenkins applies the same extension filters.
            listener = ExtensionList.create(Jenkins.get(), RunListener.class).get(BuildTriggerListener.class);
        } catch (RuntimeException | LinkageError e) {
            LOGGER.log(Level.WARNING, "Could not rediscover BuildTriggerListener", e);
            return;
        }
        if (listener == null) {
            LOGGER.fine("BuildTriggerListener is unavailable or filtered out");
            return;
        }
        // Concurrent build steps may have found the same instance. Also avoid a second copy from another loader.
        synchronized (BuildTriggerListener.class) {
            if (listeners.getDynamic(BuildTriggerListener.class.getName()) == null) {
                listener.register();
                LOGGER.warning("Restored missing BuildTriggerListener; check the controller log for extension loading errors");
            }
        }
    }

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
                    stepContext.get(TaskListener.class).getLogger().println("Build " + ModelHyperlinkNote.encodeTo("/" + run.getUrl(), run.getFullDisplayName()) + " completed: " + result.toString());
                    if (trigger.propagate && result != Result.SUCCESS) {
                        stepContext.get(FlowNode.class).addOrReplaceAction(new WarningAction(result));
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
