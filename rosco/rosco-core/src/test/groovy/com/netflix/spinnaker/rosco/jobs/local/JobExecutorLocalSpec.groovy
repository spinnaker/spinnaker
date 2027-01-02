package com.netflix.spinnaker.rosco.jobs.local

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import com.netflix.spinnaker.rosco.api.BakeStatus
import com.netflix.spinnaker.rosco.jobs.JobRequest
import com.netflix.spinnaker.rosco.jobs.config.LocalJobConfigurationProperties
import com.netflix.spinnaker.rosco.providers.util.TestDefaults
import spock.lang.Specification
import spock.lang.Subject
import spock.lang.Unroll

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class JobExecutorLocalSpec extends Specification implements TestDefaults {

  private static final String BASH_SCRIPT = """\
for i in {1..5}; do
    echo "Output \$i"
    sleep 0.1
    echo "Error \$i" >&2
    sleep 0.1
done
echo "Final output"
"""
  private static final String EXPECTED_OUTPUT = """\
Output 1
Output 2
Output 3
Output 4
Output 5
Final output
"""
  private static final String EXPECTED_LOGS = """\
Error 1
Error 2
Error 3
Error 4
Error 5
"""
  private static final String COMBINED_OUTPUT = """\
Output 1
Error 1
Output 2
Error 2
Output 3
Error 3
Output 4
Error 4
Output 5
Error 5
Final output
"""

  @Unroll
  void 'job executor runs command and captures stdout and stderr with combineStdOutAndErr set to #combineStdOutAndErr'() {
    setup:
      def jobRequest = new JobRequest(
          tokenizedCommand: ["/bin/bash", "-c", BASH_SCRIPT],
          jobId: SOME_JOB_ID,
          combineStdOutAndErr: combineStdOutAndErr)

      @Subject
      def localJobProps = new LocalJobConfigurationProperties()
      localJobProps.timeoutMinutes = 1
      def jobExecutorLocal = new JobExecutorLocal(
          registry: new SimpleMeterRegistry(),
          localJobProperties: localJobProps)
      jobExecutorLocal.init()

    when:
      def jobId = jobExecutorLocal.startJob(jobRequest)
      // Give the script time to run + 100 ms fudge factor
      sleep(3000)
      def bakeStatus = jobExecutorLocal.updateJob(jobId)

    then:
      bakeStatus != null
      bakeStatus.state == BakeStatus.State.COMPLETED
      bakeStatus.result == BakeStatus.Result.SUCCESS
      bakeStatus.outputContent == expectedOutput
      bakeStatus.logsContent == expectedLogs

    where:
      combineStdOutAndErr | expectedOutput  | expectedLogs
      true                | COMBINED_OUTPUT | COMBINED_OUTPUT
      false               | EXPECTED_OUTPUT | EXPECTED_LOGS
  }

  void 'job executor handles empty output'() {
      def jobRequest = new JobRequest(
          tokenizedCommand: ["true"],
          jobId: SOME_JOB_ID,
          combineStdOutAndErr: false)

      def localJobProps = new LocalJobConfigurationProperties()
      localJobProps.timeoutMinutes = 1
      @Subject
      def jobExecutorLocal = new JobExecutorLocal(
          registry: new SimpleMeterRegistry(),
          localJobProperties: localJobProps)
      jobExecutorLocal.init()

    when:
      def jobId = jobExecutorLocal.startJob(jobRequest)
      // Give the script time to run + 100 ms fudge factor
      sleep(3000)
      def bakeStatus = jobExecutorLocal.updateJob(jobId)

    then:
      bakeStatus != null
      bakeStatus.state == BakeStatus.State.COMPLETED
      bakeStatus.result == BakeStatus.Result.SUCCESS
      bakeStatus.outputContent == ""
      bakeStatus.logsContent == "No output from command."
  }

  void 'job executor passes jobRequest.env to the subprocess without dropping the inherited environment'() {
    setup:
      def jobRequest = new JobRequest(
          tokenizedCommand: ["/bin/bash", "-c", "echo \"HELMFILE_DISABLE_HOOKS=\$HELMFILE_DISABLE_HOOKS\"; echo \"PATH set: \$([ -n \"\$PATH\" ] && echo yes || echo no)\""],
          jobId: SOME_JOB_ID,
          combineStdOutAndErr: true,
          env: ["HELMFILE_DISABLE_HOOKS": "true"])

      def localJobProps = new LocalJobConfigurationProperties()
      localJobProps.timeoutMinutes = 1
      @Subject
      def jobExecutorLocal = new JobExecutorLocal(
          registry: new SimpleMeterRegistry(),
          localJobProperties: localJobProps)
      jobExecutorLocal.init()

    when:
      def jobId = jobExecutorLocal.startJob(jobRequest)
      sleep(1000)
      def bakeStatus = jobExecutorLocal.updateJob(jobId)

    then:
      bakeStatus != null
      bakeStatus.state == BakeStatus.State.COMPLETED
      bakeStatus.result == BakeStatus.Result.SUCCESS
      bakeStatus.outputContent.contains("HELMFILE_DISABLE_HOOKS=true")
      bakeStatus.outputContent.contains("PATH set: yes")
  }

  @Unroll
  void 'num-threads of #numThreads runs #expectedThreads job starts at the same time'() {
    setup:
      def localJobProps = new LocalJobConfigurationProperties(numThreads: numThreads)
      def jobExecutorLocal = new JobExecutorLocal(
          registry: new SimpleMeterRegistry(),
          localJobProperties: localJobProps)
      jobExecutorLocal.init()
      def active = new AtomicInteger()
      def maxActive = new AtomicInteger()
      def done = new CountDownLatch(expectedThreads * 2)

    when:
      (expectedThreads * 2).times {
        jobExecutorLocal.scheduler.createWorker().schedule({
          maxActive.accumulateAndGet(active.incrementAndGet(), { a, b -> Math.max(a, b) })
          sleep(200)
          active.decrementAndGet()
          done.countDown()
        } as Runnable)
      }

    then:
      done.await(30, TimeUnit.SECONDS)
      maxActive.get() == expectedThreads

    where:
      numThreads | expectedThreads
      3          | 3
      null       | Runtime.runtime.availableProcessors()
      0          | Runtime.runtime.availableProcessors()
  }

  void 'defaults match the previously hardcoded values'() {
    expect:
      with(new LocalJobConfigurationProperties()) {
        numThreads == null
        timeoutMinutes == 10
        startupSleepMs == 500
      }
  }
}
