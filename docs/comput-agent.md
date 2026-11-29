# Shevery Agent

Open Agent from Home or Comput. Select an API provider and model in AI settings, including a signed-in ChatGPT account, then enter a goal and start. Starting sends the goal and device context to the selected provider. Later requests include recent action results. The maximum number of proposed steps applies to each task, including declined steps. You can choose no fixed limit.

Agent asks the model for one action at a time. Review the actual device shell command or the selected module script before allowing it. The ADB syntax `adb shell …`, `adb install …` and `adb uninstall …` is translated to its on-device equivalent before review. The module runner enforces module permissions and checks that the script still matches the approved text. The model receives refusals and errors as observations and can adjust the next step.

An Android foreground service owns the task. The Agent screen and notification provide Stop. The notification can approve a short shell command or open the full review for a longer command or script. Background controls require Agent notifications to be enabled. A restored pending action still requires approval. If Android ended the app while a command was running, the Agent records an unknown outcome and does not automatically replay that action.

## Device verification

1. Start Shevery, choose an AI provider, and launch a small task that needs two commands. Confirm the first, check its exit code and output, then confirm the second.
2. Decline a proposed action on screen and in a notification. Confirm that it is not executed and the model can continue.
3. Background the app, approve a short command in the expanded notification, and reopen Agent. Check that the same task and output are visible.
4. Approve a failing command, then repeat with the Shevery service stopped between review and approval. Verify that both failures appear as observations.
5. Stop during approval and during a long-running command or module. Verify that there are no further actions.
6. Recreate the activity and restart the manager process while an action awaits approval. Check that the same command still requires confirmation. Repeat during execution and check that the command is not replayed.
7. With a finite limit selected, verify the result includes the last step outcome. Repeat without a fixed limit and confirm that every proposed action still requires approval.

## Modules, Termux and apps

The Agent sees which installed modules have an action or service script and which operations their current access settings allow. A web-only module has no script for Agent to run. Each catalog search, install and removal requires approval. An install preview names the catalog repository and module ID, and installation verifies that the package contains that ID. The install action does not replace existing modules.

Termux commands use Termux's Run Command permission and its `allow-external-apps=true` setting. This executes in the Termux environment and returns the exit code and output when Termux reports them. Stopping Agent cancels the wait for the result. Termux owns the dispatched process.

On Android 13 or newer, the optional Shevery Agent accessibility service can type one approved line into a focused Termux terminal. Enable the service in Accessibility settings, approve the line in Agent, then open Termux. Check the inserted text and press Enter in Termux. This input path does not collect terminal transcripts.

Legacy and Shevery apps support the existing Android app operations. To expose an app-specific action, an app with a current grant must implement the named-action provider from Shevery-API and advertise its supported operations. Agent presents the package and action ID for approval and rechecks the grant before calling the app.
