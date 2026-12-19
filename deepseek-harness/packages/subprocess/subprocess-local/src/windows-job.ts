/** Windows parent-side launch stub (Windows Job containment removed in Unix/Android build). */

import type { spawn } from 'node:child_process'
import { SubprocessError } from '@deepseek-ai/dsh-subprocess'
import type { SubprocessSpawnSpec } from '@deepseek-ai/dsh-subprocess'
import type { ManagedProcessLaunch } from './managed-owner.ts'
import type { RunnerInvocation } from './runner-launch.ts'

/** Test seams retained for interface compatibility. */
export interface WindowsJobInternals {
  spawn?: typeof spawn
  runnerInvocation?: RunnerInvocation
  resolveRunnerInvocation?: () => RunnerInvocation
  runnerAvailable?: (invocation: RunnerInvocation) => boolean
}

/**
 * Windows native Job containment is unavailable in this non-Windows build.
 */
export function probeWindowsJob(_internals: WindowsJobInternals = {}): boolean {
  return false
}

/**
 * Windows native Job containment is unavailable in this non-Windows build.
 */
export function launchWindowsJob(
  _spec: SubprocessSpawnSpec,
  _targetEnv: Record<string, string>,
  _internals: WindowsJobInternals = {},
): ManagedProcessLaunch {
  throw new SubprocessError(
    'subprocess-local: Windows Job containment is not supported in this build',
    'SUBPROCESS_RUNNER_FAILED',
  )
}
