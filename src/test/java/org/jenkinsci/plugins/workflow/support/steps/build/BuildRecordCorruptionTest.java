package org.jenkinsci.plugins.workflow.support.steps.build;

import com.thoughtworks.xstream.XStream;
import com.thoughtworks.xstream.converters.Converter;
import com.thoughtworks.xstream.converters.MarshallingContext;
import com.thoughtworks.xstream.converters.UnmarshallingContext;
import com.thoughtworks.xstream.io.HierarchicalStreamReader;
import com.thoughtworks.xstream.io.HierarchicalStreamWriter;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import jenkins.model.InterruptedBuildAction;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.FlowDurabilityHint;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.job.properties.DurabilityHintJobProperty;
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A concurrent change to an interruption must not leave an unreadable build record. */
@WithJenkins
class BuildRecordCorruptionTest {

    @SuppressWarnings("unused")
    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    @ParameterizedTest(name = "{0}, retainCancellationCause={1}")
    @CsvSource({
        "PERFORMANCE_OPTIMIZED, false",
        "PERFORMANCE_OPTIMIZED, true",
        "MAX_SURVIVABILITY, false"
    })
    void preservesBuildRecordAfterConcurrentMutation(
            FlowDurabilityHint hint, boolean retainCancellationCause, JenkinsRule j) throws Exception {
        j.jenkins.setQuietPeriod(0);
        WorkflowJob downstream = j.createProject(WorkflowJob.class, "downstream");
        downstream.addProperty(new DurabilityHintJobProperty(hint));
        downstream.setDefinition(new CpsFlowDefinition("semaphore 'downstream'", true));
        WorkflowJob upstream = j.createProject(WorkflowJob.class, "upstream");
        upstream.setDefinition(new CpsFlowDefinition("""
                parallel first: { build job: 'downstream', wait: true, propagate: false },
                         second: { build job: 'downstream', wait: true, propagate: false },
                         failure: { semaphore 'fail'; error 'fail fast' }, failFast: true
                """, true));
        WorkflowRun parent = upstream.scheduleBuild2(0).getStartCondition().get();
        SemaphoreStep.waitForStart("downstream/1", null);
        SemaphoreStep.waitForStart("downstream/2", null);
        WorkflowRun first = downstream.getBuildByNumber(1);
        WorkflowRun second = downstream.getBuildByNumber(2);
        BuildTriggerAction firstAction = first.getAction(BuildTriggerAction.class);
        BuildTriggerAction.Trigger firstTrigger = BuildTriggerAction.triggersFor(first).iterator().next();
        BuildTriggerAction.Trigger secondTrigger = BuildTriggerAction.triggersFor(second).iterator().next();
        SemaphoreStep.success("fail/1", null);
        j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(parent));
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(first));
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(second));
        FlowInterruptedException original = assertInstanceOf(
                FlowInterruptedException.class, firstTrigger.interruptionForCallback());
        assertSame(original, secondTrigger.interruptionForCallback());
        assertFalse(firstTrigger.propagate);
        assertEquals(hint, first.getExecution().getDurabilityHint());

        // Restore the trigger action removed by finalization so the save can overlap mutation
        // without depending on downstream finalization timing.
        if (retainCancellationCause) {
            InterruptedBuildAction cancellation = first.getAction(InterruptedBuildAction.class);
            assertInstanceOf(BuildTriggerCancelledCause.class, cancellation.getCauses().get(0));
        } else {
            first.removeActions(InterruptedBuildAction.class);
        }
        first.addAction(firstAction);
        var file = first.getRootDir().toPath().resolve("build.xml");
        IOException beforeSave = new IOException("callback exception added after cancellation");
        original.addSuppressed(beforeSave);
        PausingConverter converter = new PausingConverter();
        Run.XSTREAM2.registerConverter(converter, XStream.PRIORITY_VERY_HIGH);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var saving = executor.submit(() -> {
                first.save();
                return null;
            });
            assertTrue(converter.entered.await(30, TimeUnit.SECONDS), "save reached the interruption");
            String duringSave = "callback exception added during save";
            try {
                // Reproduce the failed CPS context lookup while the downstream run is saving.
                IOException missingThread = assertThrows(IOException.class,
                        () -> secondTrigger.context.get(TaskListener.class));
                assertTrue(missingThread.getMessage().contains("cannot find current thread"), missingThread.toString());
                original.addSuppressed(new IOException(duringSave, missingThread));
            } finally {
                converter.resume.countDown();
            }
            saving.get(30, TimeUnit.SECONDS);
            String xml = Files.readString(file);
            assertFalse(xml.contains(beforeSave.getMessage()), "saved snapshot excludes changes after cancellation");
            assertFalse(xml.contains(duringSave), "saved snapshot excludes changes during serialization");
            first.reload();
            assertEquals(Result.ABORTED, first.getResult());

            BuildTriggerAction.Trigger reloaded = BuildTriggerAction.triggersFor(first).iterator().next();
            FlowInterruptedException restored = assertInstanceOf(
                    FlowInterruptedException.class, reloaded.interruptionForCallback());
            assertNotSame(original, restored);
            assertEquals(original.getResult(), restored.getResult());
            assertEquals(original.isActualInterruption(), restored.isActualInterruption());
            assertEquals(original.getCauses().get(0).getShortDescription(),
                    restored.getCauses().get(0).getShortDescription());
            int suppressedCount = restored.getSuppressed().length;
            restored.addSuppressed(new IOException("callback exception added after reload"));
            assertEquals(suppressedCount, reloaded.interruptionForCallback().getSuppressed().length);
        } finally {
            converter.resume.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "save thread terminated");
        }
    }

    /** Pauses serialization as XStream reaches the interruption. */
    private static final class PausingConverter implements Converter {
        private final Converter delegate =
                Run.XSTREAM2.getConverterLookup().lookupConverterForType(FlowInterruptedException.class);
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);

        @Override public boolean canConvert(Class type) {
            return type == FlowInterruptedException.class;
        }

        @Override public void marshal(Object source, HierarchicalStreamWriter writer, MarshallingContext context) {
            entered.countDown();
            try {
                if (!resume.await(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("serialization was not released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            delegate.marshal(source, writer, context);
        }

        @Override public Object unmarshal(HierarchicalStreamReader reader, UnmarshallingContext context) {
            return delegate.unmarshal(reader, context);
        }
    }
}
