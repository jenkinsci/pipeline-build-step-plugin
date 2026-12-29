package org.jenkinsci.plugins.workflow.support.steps.build;

import hudson.ExtensionComponent;
import hudson.init.InitMilestone;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Queue;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.listeners.RunListener;
import hudson.tasks.LogRotator;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import jenkins.ExtensionFilter;
import jenkins.model.BuildDiscarderProperty;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsFlowExecution;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.support.steps.build.DownstreamBuildAction.DownstreamBuild;
import org.junit.jupiter.api.Test;

import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.any;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import org.jvnet.hudson.test.LogRecorder;
import static org.jvnet.hudson.test.LogRecorder.recorded;

class BuildTriggerStepRestartTest {

    @SuppressWarnings("unused")
    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void recoverListenerDuringStartup() throws Throwable {
        sessions.then(j -> assertNotNull(RunListener.all().get(BuildTriggerListener.class)));
    }

    /** Skip the first discovery, which leaves the cached list incomplete. */
    @TestExtension("recoverListenerDuringStartup")
    public static final class SkipFirstListenerLookup extends ExtensionFilter {
        private final AtomicBoolean first = new AtomicBoolean(true);

        @Override public <T> boolean allows(Class<T> type, ExtensionComponent<T> component) {
            return type != RunListener.class || !(component.getInstance() instanceof BuildTriggerListener)
                    || !first.getAndSet(false);
        }
    }

    @Test
    void recoverListenerOnResume() throws Throwable {
        sessions.then(j -> {
            j.jenkins.setNumExecutors(0);
            j.createFreeStyleProject("ds");
            WorkflowJob us = j.createProject(WorkflowJob.class, "us");
            us.setDefinition(new CpsFlowDefinition("build job: 'ds', quietPeriod: 0", true));
            WorkflowRun run = us.scheduleBuild2(0).waitForStart();
            j.waitForMessage("Scheduling project:", run);
            ((CpsFlowExecution) run.getExecutionPromise().get()).waitForSuspension();
            assertFreeStyleProjectsInQueue(1, j);
        });
        sessions.then(j -> {
            await().atMost(15, TimeUnit.SECONDS).until(() -> RunListener.all().get(BuildTriggerListener.class) != null);
            j.jenkins.setNumExecutors(2);
            WorkflowRun run = j.jenkins.getItemByFullName("us", WorkflowJob.class).getLastBuild();
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            j.assertLogContains("completed: SUCCESS", run);
        });
    }

    /** The listener is unavailable even during the initializer's retry, but available when steps resume. */
    @TestExtension("recoverListenerOnResume")
    public static final class SkipListenerUntilStartupCompletes extends ExtensionFilter {
        @Override public <T> boolean allows(Class<T> type, ExtensionComponent<T> component) {
            return type != RunListener.class || !(component.getInstance() instanceof BuildTriggerListener)
                    || Jenkins.get().getInitLevel() == InitMilestone.COMPLETED;
        }
    }

    @Test
    void restartBetweenJobs() throws Throwable {
        sessions.then(j -> {
                              j.jenkins.setNumExecutors(0);
                              FreeStyleProject p1 = j.createFreeStyleProject("test1");
                              WorkflowJob foo = j.createProject(WorkflowJob.class, "foo");
                              foo.setDefinition(new CpsFlowDefinition("build 'test1'", true));
                              WorkflowRun b = foo.scheduleBuild2(0).waitForStart();
                              j.waitForMessage("Scheduling project", b);
                              CpsFlowExecution e = (CpsFlowExecution) b.getExecutionPromise().get();
                              e.waitForSuspension();
                              assertFreeStyleProjectsInQueue(1, j);
                          }
        );

        sessions.then(j -> {
                assertFreeStyleProjectsInQueue(1, j);
                j.jenkins.setNumExecutors(2);
        });

        sessions.then(j -> {
                              j.waitUntilNoActivity();
                              FreeStyleProject p1 = j.jenkins.getItemByFullName("test1", FreeStyleProject.class);
                              FreeStyleBuild r = p1.getLastBuild();
                              assertNotNull(r);
                              assertEquals(1, r.number);
                              assertEquals(Result.SUCCESS, r.getResult());
                              assertFreeStyleProjectsInQueue(0, j);
                              WorkflowJob foo = j.jenkins.getItemByFullName("foo", WorkflowJob.class);
                              assertNotNull(foo);
                              WorkflowRun r2 = foo.getLastBuild();
                              assertNotNull(r2);
                              j.assertBuildStatusSuccess(r2);
        });
    }

    @Test
    void downstreamBuildActionUpstreamCompletesBeforeDownstreamStarts() throws Throwable {
        sessions.then(j -> {
            FreeStyleProject downstream = j.createFreeStyleProject("downstream");
            downstream.setAssignedLabel(Label.parseExpression("agent"));
            WorkflowJob upstream = j.jenkins.createProject(WorkflowJob.class, "upstream");
            upstream.setDefinition(new CpsFlowDefinition("build job: 'downstream', wait: false", true));
            WorkflowRun upstreamRun = j.buildAndAssertSuccess(upstream);
            // Check action while the build is still in the queue.
            String buildStepId = BuildTriggerStepTest.findFirstNodeWithDescriptor(upstreamRun.getExecution(), BuildTriggerStep.DescriptorImpl.class).getId();
            var downstreamBuildAction = upstreamRun.getAction(DownstreamBuildAction.class);
            var downstreamBuild = downstreamBuildAction.getDownstreamBuilds().get(0);
            assertThat(downstreamBuild.getFlowNodeId(), equalTo(buildStepId));
            assertThat(downstreamBuild.getJobFullName(), equalTo(downstream.getFullName()));
            assertThat(downstreamBuild.getBuildNumber(), nullValue());
            assertThat(downstreamBuild.getBuild(), nullValue());
            // Check again once the build has started.
            j.createOnlineSlave(Label.parseExpression("agent"));
            await().atMost(10, TimeUnit.SECONDS).until(downstreamBuild::getBuildNumber, notNullValue());
            Run<?, ?> downstreamRun = downstream.getLastBuild();
            assertThat(downstreamBuild.getJobFullName(), equalTo(downstream.getFullName()));
            assertThat(downstreamBuild.getBuildNumber(), equalTo(downstreamRun.getNumber()));
            assertThat(downstreamBuild.getBuild(), equalTo(downstreamRun));
            j.waitForCompletion(downstreamRun);
        });
        sessions.then(j -> {
            FreeStyleProject downstream = j.jenkins.getItemByFullName("downstream", FreeStyleProject.class);
            WorkflowJob upstream = j.jenkins.getItemByFullName("upstream", WorkflowJob.class);
            WorkflowRun upstreamRun = upstream.getLastBuild();
            String buildStepId = BuildTriggerStepTest.findFirstNodeWithDescriptor(upstreamRun.getExecution(), BuildTriggerStep.DescriptorImpl.class).getId();
            var downstreamBuildAction = upstreamRun.getAction(DownstreamBuildAction.class);
            var downstreamBuild = downstreamBuildAction.getDownstreamBuilds().get(0);
            assertThat(downstreamBuild.getFlowNodeId(), equalTo(buildStepId));
            assertThat(downstreamBuild.getJobFullName(), equalTo(downstream.getFullName()));
            assertThat(downstreamBuild.getBuildNumber(), equalTo(downstream.getLastBuild().getNumber()));
            assertThat(downstreamBuild.getBuild(), equalTo(downstream.getLastBuild()));
        });
    }

    @Test
    void downstreamBuildActionMultipleBuilds() throws Throwable {
        sessions.then(j -> {
            FreeStyleProject downstream = j.createFreeStyleProject("downstream");
            WorkflowJob upstream = j.jenkins.createProject(WorkflowJob.class, "upstream");
            upstream.setDefinition(new CpsFlowDefinition("build 'downstream'; build 'downstream'", true));
            WorkflowRun upstreamRun = j.buildAndAssertSuccess(upstream);
            List<DownstreamBuild> downstreamBuilds = upstreamRun.getAction(DownstreamBuildAction.class).getDownstreamBuilds();
            await().atMost(10, TimeUnit.SECONDS).until(
                    () -> downstreamBuilds.stream().map(DownstreamBuild::getBuildNumber).filter(Objects::nonNull).count(),
                    equalTo(2L));
            for (Run<?, ?> downstreamRun : downstream.getBuilds()) {
                String nodeId = downstreamRun.getCause(BuildUpstreamCause.class).getNodeId();
                var downstreamBuild = downstreamBuilds.stream().filter(db -> db.getFlowNodeId().equals(nodeId)).findFirst().get();
                assertThat(downstreamBuild.getJobFullName(), equalTo(downstream.getFullName()));
                assertThat(downstreamBuild.getBuildNumber(), equalTo(downstreamRun.getNumber()));
                assertThat(downstreamBuild.getBuild(), equalTo(downstreamRun));
            }
        });
        sessions.then(j -> {
            FreeStyleProject downstream = j.jenkins.getItemByFullName("downstream", FreeStyleProject.class);
            WorkflowJob upstream = j.jenkins.getItemByFullName("upstream", WorkflowJob.class);
            WorkflowRun upstreamRun = upstream.getLastBuild();
            List<DownstreamBuild> downstreamBuilds = upstreamRun.getAction(DownstreamBuildAction.class).getDownstreamBuilds();
            for (Run<?, ?> downstreamRun : downstream.getBuilds()) {
                String nodeId = downstreamRun.getCause(BuildUpstreamCause.class).getNodeId();
                var downstreamBuild = downstreamBuilds.stream().filter(db -> db.getFlowNodeId().equals(nodeId)).findFirst().get();
                assertThat(downstreamBuild.getJobFullName(), equalTo(downstream.getFullName()));
                assertThat(downstreamBuild.getBuildNumber(), equalTo(downstreamRun.getNumber()));
                assertThat(downstreamBuild.getBuild(), equalTo(downstreamRun));
            }
        });
    }

    private static void assertFreeStyleProjectsInQueue(int count, JenkinsRule j) {
        Queue.Item[] items = j.jenkins.getQueue().getItems();
        int actual = 0;
        for (Queue.Item item : items) {
            if (item.task instanceof FreeStyleProject) {
                actual++;
            }
        }
        assertEquals(count, actual, Arrays.toString(items));
    }

    @Test
    void upstreamBuildDeletion() throws Throwable {
        buildDeletion(1, 2);
    }

    @Test
    void downstreamBuildDeletion() throws Throwable {
        buildDeletion(2, 1);
    }

    private void buildDeletion(int upstreamNumToKeep, int downstreamNumToKeep) throws Throwable {
        sessions.then(r -> {
            r.jenkins.setQuietPeriod(0);
            var ds = r.jenkins.createProject(WorkflowJob.class, "ds");
            ds.setDefinition(new CpsFlowDefinition("echo 'ran'", true));
            ds.addProperty(new BuildDiscarderProperty(new LogRotator(-1, downstreamNumToKeep, -1, -1)));
            var us = r.jenkins.createProject(WorkflowJob.class, "us");
            us.setDefinition(new CpsFlowDefinition("build 'ds'", true));
            us.addProperty(new BuildDiscarderProperty(new LogRotator(-1, upstreamNumToKeep, -1, -1)));
            r.buildAndAssertSuccess(us);
            r.buildAndAssertSuccess(us);
        });
        sessions.then(r -> {
            try (var logging = new LogRecorder().record("org.jenkinsci.plugins.workflow", Level.WARNING).capture(100)) {
                r.buildAndAssertSuccess(r.jenkins.getItemByFullName("us", WorkflowJob.class));
                assertThat(logging, not(recorded(Level.WARNING, anyOf(any(String.class), nullValue()))));
            }
        });
    }

}
