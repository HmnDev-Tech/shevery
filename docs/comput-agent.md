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

## Modules and apps

The Agent lists the scripts available in installed modules and checks their access settings. Catalog search, installation and removal each require approval.

An app can offer named actions through the provider in Shevery-API. The Agent checks that the app requests the native Shevery permission, has an active grant and advertises the action. It checks again before sending the approved request. Legacy-only apps are ineligible.

An update to this version closes the previously saved Agent task. Completed summaries remain in task history.
