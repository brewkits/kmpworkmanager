# App Store Review and Background Tasks

This library runs many kinds of work behind two `BGTaskScheduler` identifiers. Apple's rules are about what that work
does for the user, not about how many identifiers there are. This page lists the rules that matter and what to check
before you submit. It is our reading, not legal advice. The
[App Review Guidelines](https://developer.apple.com/app-store/review/guidelines/) are what counts, and they change.

## The guidelines that matter

| Guideline | What it says | What it means here |
|---|---|---|
| [2.5.4](https://developer.apple.com/app-store/review/guidelines/#2.5.4) | "Multitasking apps may only use background services for their intended purposes: VoIP, audio playback, location, task completion, local notifications, etc." | Background work should complete something that the user wants from the app. |
| [2.5.1](https://developer.apple.com/app-store/review/guidelines/#2.5.1) | "Apps should use APIs and frameworks for their intended purposes and indicate that integration in their app description." | Do not use `BGTaskScheduler` to keep the app alive. |
| [2.4.2](https://developer.apple.com/app-store/review/guidelines/#2.4.2) | Apps should use power efficiently, and not run unrelated background processes such as cryptocurrency mining. | Keep work rare and short, and use constraints. |
| [5.1.1](https://developer.apple.com/app-store/review/guidelines/#5.1.1) | The privacy policy has to say what data the app collects and how (i), and collecting user or usage data needs consent (ii). | An upload in the background needs the same consent as one in the foreground. |

## The identifiers

| Identifier in `Info.plist` | What runs under it |
|---|---|
| `kmp_master_dispatcher_task` | All single tasks whose ID is not in `Info.plist` |
| `kmp_chain_executor_task` | All task chains |
| An identifier of your own | The one task with that ID |

Their names say nothing about your app. If a feature should have an identifier that describes it, such as
`com.example.photo-backup`, add it to `Info.plist`, register `handleSingleTask` for it and use it as the task ID. This
works for single tasks only: a chain always runs under `kmp_chain_executor_task`.

## What fits, and what does not

Fits the purpose of background tasks:

- Backing up photos that the user chose to back up
- Sending changes that the user made offline
- Refreshing content that the user will see
- Cleaning up caches and logs

Likely to cause questions, or against the guidelines:

- Tasks that only make the user look active in your statistics
- Collecting location or usage data without consent, or for a feature that the user does not use
- Mining or other computing that has nothing to do with the app
- Anything that the privacy policy does not mention

## Before you submit

- [ ] Every worker belongs to a feature that you could explain to a user in one sentence.
- [ ] `Info.plist` lists only the identifiers that you use, and only the `UIBackgroundModes` that they need.
- [ ] The app description mentions larger background work, for example "backs up your photos over Wi-Fi".
- [ ] The privacy policy covers the data that your workers send, also through other companies' SDKs.
- [ ] Large transfers set `requiresUnmeteredNetwork = true`, or the user can choose to use mobile data.
- [ ] Periodic tasks run as rarely as the feature allows.

## If the app is rejected

Read the guideline that the message names, and answer in App Store Connect. For 2.5.4, explain which feature uses the
background work and how the reviewer can see it, ideally with a recording. Remove identifiers and background modes that
no feature uses.

## See also

- [iOS Hard Limits](IOS_BGTASK_LIMITS.md)
- [iOS Best Practices](ios-best-practices.md)
- [Apple: Background Tasks](https://developer.apple.com/documentation/backgroundtasks)
