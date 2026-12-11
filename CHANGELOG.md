

# [0.3.0](https://github.com/supertokens/supertokens-rownd-android/compare/v0.2.0...v0.3.0) (2026-12-11)


### Bug Fixes

* **android:** align Google reconnect notices and response verification ([c847534](https://github.com/supertokens/supertokens-rownd-android/commit/c847534589c3f43afa211e8fa97a9fa1e9c09f1b))
* **android:** handle derived Google user type and missing failure reasons ([079655a](https://github.com/supertokens/supertokens-rownd-android/commit/079655a4692526e7954c6f3c183bbb1b3d75e76c))
* **android:** handle Google reconnect picker and session lifecycle ([09999ce](https://github.com/supertokens/supertokens-rownd-android/commit/09999ce9ebbcdc9bc89b93039d40acec9d909a60))
* **android:** link native Google sign-in only on explicit connect ([3a4bddc](https://github.com/supertokens/supertokens-rownd-android/commit/3a4bddc9c899aa72702a169a736d431201d24fc2))
* **android:** reject new Google sessions before email-change adoption ([a392bad](https://github.com/supertokens/supertokens-rownd-android/commit/a392badfb9443e2f13646995c39944ddacad85c4))
* **android:** separate Hub error providers from sign-in launch hints ([2ee2e03](https://github.com/supertokens/supertokens-rownd-android/commit/2ee2e03722c6e13635f63ae73d91477695dae379))
* detect anonymous Google upgrades before profile load ([3f602b1](https://github.com/supertokens/supertokens-rownd-android/commit/3f602b1f91862a5bb16b97edc7ac47e0bcf3c699))
* don't crash the host app when the system WebView is unavailable ([060ad43](https://github.com/supertokens/supertokens-rownd-android/commit/060ad4348051207015eb86c2289c17bd4ad81f29))
* require native Google session adoption and explicit linking ([6673c18](https://github.com/supertokens/supertokens-rownd-android/commit/6673c18df11be8e94e42b7e42adba1cba41da781))


### Features

* **android:** reconnect disconnected Google sign-in methods ([c987d56](https://github.com/supertokens/supertokens-rownd-android/commit/c987d56408565b3b71bd006b057024d13480c0dd))

# [0.2.0](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.21...v0.2.0) (2026-12-04)


### Bug Fixes

* support keyless compact link configuration ([0e29900](https://github.com/supertokens/supertokens-rownd-android/commit/0e29900fd03e2191d7e99175e1a16ecad41817c1))


### Features

* route short Android sign-in links to the Hub ([cb56f3a](https://github.com/supertokens/supertokens-rownd-android/commit/cb56f3ac9d1a47945e633d005019597ab06fe3e5))
* support compact magic links opened in the Hub ([60c2b38](https://github.com/supertokens/supertokens-rownd-android/commit/60c2b388286539fb7e5232dc69a327d816fcc199))

## [0.1.21](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.20...v0.1.21) (2026-11-30)


### Bug Fixes

* adopt a replacement session left by a failed email verification ([a0cb0ab](https://github.com/supertokens/supertokens-rownd-android/commit/a0cb0abbb0cf5d09c355a063af70983e88e30b1d))
* apply the native email verification timeout to the response wait ([f23f0fe](https://github.com/supertokens/supertokens-rownd-android/commit/f23f0fea900e31ad4dc5305f54e0756ebc5ef0f8))
* bind native email verification to the initiating Android session ([748f27c](https://github.com/supertokens/supertokens-rownd-android/commit/748f27c957ba50a1da5a687274a76e8ea85b02d4))
* close the Hub instead of crashing the host app when the WebView renderer dies ([2dc6dba](https://github.com/supertokens/supertokens-rownd-android/commit/2dc6dba8a5576d9f41d5f2094bb8f3c0629422c3))
* discard and revoke a verification session nobody will adopt ([67f20dd](https://github.com/supertokens/supertokens-rownd-android/commit/67f20ddb6e6159fca7a6679c881e7caaeadc9cc8))
* discard idle sockets for native email verification ([b3e56b5](https://github.com/supertokens/supertokens-rownd-android/commit/b3e56b5039be4d5c7470baaf0c6dc6361ebf183e))
* finish native email verification after the Hub page closes ([f03a83c](https://github.com/supertokens/supertokens-rownd-android/commit/f03a83ca930e580a826ed97cb7e168b2380d45bd))
* harden native email verification refresh probe and front-token validation ([3f53749](https://github.com/supertokens/supertokens-rownd-android/commit/3f53749168f8b4ee07e2a68cc0e8be3ec094df0a))
* keep the verification session when the store is not yet reconciled ([c876466](https://github.com/supertokens/supertokens-rownd-android/commit/c87646690729178c273a45e3935c8abd80fbc406))
* prevent native verification POST replays and close its transport ([32532d6](https://github.com/supertokens/supertokens-rownd-android/commit/32532d6eb79090017f130dbd67a3b760fb7de0b0))
* reject unrelated sessions returned by Android verification ([12a5fec](https://github.com/supertokens/supertokens-rownd-android/commit/12a5fec8d58e4dfdd6cf748962825a0282ee237a))

## [0.1.20](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.19...v0.1.20) (2026-11-30)

## [0.1.19](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.18...v0.1.19) (2026-11-05)


### Bug Fixes

* accept build-tools 37 APK signer output ([cbc6195](https://github.com/supertokens/supertokens-rownd-android/commit/cbc61955a175d35c6543461ac1c521fecd9d5f13))
* align CI harness with Hub integration fixtures ([4f5c60d](https://github.com/supertokens/supertokens-rownd-android/commit/4f5c60d0b46631cbc767b7f2a161478963e8834e))
* align release E2E with qualified PR fixtures ([9ce4291](https://github.com/supertokens/supertokens-rownd-android/commit/9ce4291fa0be840c9d0bd2167fb48655c6691c5f))
* apply profile responses only for the latest request of the current session ([44b06f9](https://github.com/supertokens/supertokens-rownd-android/commit/44b06f9cfb44df9ada0ea8d184d7ec754ecb50d1))
* assert real Hub UI through rendered DOM fixtures ([1479821](https://github.com/supertokens/supertokens-rownd-android/commit/147982138b922aea9594fdc27af4e5e8549e6f85))
* build rph_init from one coherent read of the SDK session ([505efeb](https://github.com/supertokens/supertokens-rownd-android/commit/505efeba9526d92a8fe8664f08a38a6d3befd72b))
* control readiness fixture order and close active verification WebView ([e64b4c8](https://github.com/supertokens/supertokens-rownd-android/commit/e64b4c896b286e726b6ad469e1393638f4761efb))
* follow SuperTokens session events in the Rownd store ([73e6080](https://github.com/supertokens/supertokens-rownd-android/commit/73e6080f6c692bb204468dc5e7c5278afad4a6d3))
* ignore Hub messages from a document of another session ([fcfe613](https://github.com/supertokens/supertokens-rownd-android/commit/fcfe613b9aff976218c3b8f84a85b0c4e24d3d1a))
* keep the saved profile result and report what a profile response applied ([45bccc2](https://github.com/supertokens/supertokens-rownd-android/commit/45bccc20188a54acef7075bf00cab8e29deef413))
* prepare Chrome display for verification E2E ([6500725](https://github.com/supertokens/supertokens-rownd-android/commit/650072513601f27ea890cd918cfcc37974b435dc))
* provision compatible CI WebViews and harden harness cleanup ([a64d606](https://github.com/supertokens/supertokens-rownd-android/commit/a64d606118e569fbc72e8f7965f1a162e33971ad))
* rebuild session state from the SDK on startup ([78c1aae](https://github.com/supertokens/supertokens-rownd-android/commit/78c1aaebcfe8ecabfb1098e02804e8011d98194d))
* recover from broken streamed WebView installs ([520d606](https://github.com/supertokens/supertokens-rownd-android/commit/520d606954fea36fdf098833c8ea5ba0b8dc25f7))
* report real Hub verification state on Compose timeouts ([e2c097a](https://github.com/supertokens/supertokens-rownd-android/commit/e2c097a624dad40ffaa32e59dd45a54db00ec50a))
* report the app as initialized only after the startup session is settled ([ea9197e](https://github.com/supertokens/supertokens-rownd-android/commit/ea9197e9949f1b777dbbcb2ec557139c18c2c434))
* run emulator checks in one shell and pin backend fixture ([303145f](https://github.com/supertokens/supertokens-rownd-android/commit/303145f6179b4050fdff7651eed601ab4a5cb480))
* sign out on a profile 404 only for the session that received it ([56ac509](https://github.com/supertokens/supertokens-rownd-android/commit/56ac509739fe46e1af3eb7a2a2d5524567bd1f87))
* start another session without the profile of the previous one ([56d34a0](https://github.com/supertokens/supertokens-rownd-android/commit/56d34a0afa94a1cac19c6b294f87870a59475cfd))

## [0.1.18](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.17...v0.1.18) (2026-10-16)


### Bug Fixes

* omit default Apple callback URL from Hub configuration ([3ffcb52](https://github.com/supertokens/supertokens-rownd-android/commit/3ffcb52b2381507740386e384ee657df1bc2dc23))
* resume email changes and refresh verified native profiles ([430d05f](https://github.com/supertokens/supertokens-rownd-android/commit/430d05ff20b1c70932c691106e6e0b253429c7d6))

## [0.1.17](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.15...v0.1.17) (2026-10-03)


### Bug Fixes

* restore published release version and limit version bump targets ([b954785](https://github.com/supertokens/supertokens-rownd-android/commit/b9547852513b32c0be68ee0aae27328f480ff777))

## [0.1.16](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.15...v0.1.16) (2026-10-01)

## [0.1.15](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.14...v0.1.15) (2026-09-29)


### Bug Fixes

* clear legacy session when token refresh fails ([4e5fba0](https://github.com/supertokens/supertokens-rownd-android/commit/4e5fba090f23859a7d876d4efb5cf3ad03c95f38))

## [0.1.14](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.13...v0.1.14) (2026-09-22)


### Bug Fixes

* preserve Hub sign-in method in fallback completion events ([aee104e](https://github.com/supertokens/supertokens-rownd-android/commit/aee104e6824d1c162884334120ee99a56ef93cf7))

## [0.1.13](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.12...v0.1.13) (2026-09-21)


### Bug Fixes

* **android:** add close action to Hub load error screen ([804f0c7](https://github.com/supertokens/supertokens-rownd-android/commit/804f0c7de72eddae5c5746ad825918d3493c09b9))

## [0.1.12](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.11...v0.1.12) (2026-09-21)


### Bug Fixes

* preserve accepted sign-out and restore sign-in handoffs ([77542ef](https://github.com/supertokens/supertokens-rownd-android/commit/77542ef94dc3749787ffa821f45af25db01d0dea))
* recover signed-out ManageAccount in a fresh native sign-in sheet ([412c3c2](https://github.com/supertokens/supertokens-rownd-android/commit/412c3c20b6de85b7bbbc52be7c2c533dad66b396))
* replace stuck Hub loaders with retryable errors ([8034d81](https://github.com/supertokens/supertokens-rownd-android/commit/8034d81dd00668ea49b5b5e27018ee589e93c8db))

## [0.1.11](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.10...v0.1.11) (2026-09-11)


### Bug Fixes

* clear failed legacy migrations and guard native session adoption ([5289dcf](https://github.com/supertokens/supertokens-rownd-android/commit/5289dcf01c9a9e4fabdb6b2ad010bb5c9a965885))
* preserve Android sessions during temporary refresh failures ([ec125a8](https://github.com/supertokens/supertokens-rownd-android/commit/ec125a8694df338239bb115eb8636cc25187d084))
* preserve native sessions during Hub authentication failures ([332415f](https://github.com/supertokens/supertokens-rownd-android/commit/332415f8053d582ecdc7d40385a1aa9b2e7a09ea))

## [0.1.10](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.9...v0.1.10) (2026-08-19)


### Bug Fixes

* harden Hub lifecycle synchronization ([5c497c6](https://github.com/supertokens/supertokens-rownd-android/commit/5c497c690c2450edc4899c8a5baa3b5629cbd791))
* synchronize Hub readiness and dismissal ([38a297b](https://github.com/supertokens/supertokens-rownd-android/commit/38a297bd1c19183cb33b3bf95f30c932587036da))

## [0.1.9](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.8...v0.1.9) (2026-08-19)


### Bug Fixes

* synchronize Hub lifecycle with activity state ([862e256](https://github.com/supertokens/supertokens-rownd-android/commit/862e2560b99a19dfe791f4bfd04aefe94744a4fa))

## [0.1.8](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.7...v0.1.8) (2026-08-18)


### Bug Fixes

* handle opaque URLs in pending Hub requests ([c8cc6ec](https://github.com/supertokens/supertokens-rownd-android/commit/c8cc6ec2f043c6ac8d1149bc157a5c6f36a959bd))

## [0.1.7](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.6...v0.1.7) (2026-08-18)


### Bug Fixes

* allow missing user verification fields ([efbc573](https://github.com/supertokens/supertokens-rownd-android/commit/efbc5731c51a136be31249a9540aa080fc41f07b))

## [0.1.6](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.5...v0.1.6) (2026-08-11)


### Bug Fixes

* Handle native pending email verification ([6635532](https://github.com/supertokens/supertokens-rownd-android/commit/66355321323967131f3dd3f959f5c504ae430b23))

## [0.1.5](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.4...v0.1.5) (2026-08-06)


### Bug Fixes

* prevent OAuth callbacks from replaying sign-in ([08c6b96](https://github.com/supertokens/supertokens-rownd-android/commit/08c6b9624c6223264f92a035621bc0d64d0c18cc))

## [0.1.4](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.3...v0.1.4) (2026-08-05)


### Bug Fixes

* Handle apple sign in ([93592e1](https://github.com/supertokens/supertokens-rownd-android/commit/93592e178691d2c831b191325bd3fd3547531f1b))

## [0.1.3](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.2...v0.1.3) (2026-07-31)


### Bug Fixes

* Add appVariantId in config and include it in login requests ([8a9d4ab](https://github.com/supertokens/supertokens-rownd-android/commit/8a9d4ab24f8e9010d141435e76baa9919f646a56))

## [0.1.2](https://github.com/supertokens/supertokens-rownd-android/compare/v0.1.1...v0.1.2) (2026-07-27)


### Bug Fixes

* handle magic links on warm app starts ([d79cd41](https://github.com/supertokens/supertokens-rownd-android/commit/d79cd415a5e568d81ccc005677bcef8b19e54808))

# 0.1.0

Initial production release of the SuperTokens Rownd Android SDK.



# [4.1.0](https://github.com/rownd/android/compare/4.0.0...4.1.0) (2026-01-19)


### Bug Fixes

* update Composables Core to 1.37.0 for Expo DevClient compatibility ([#72](https://github.com/rownd/android/issues/72)) ([3b41b4b](https://github.com/rownd/android/commit/3b41b4bbc5d07a31692492a932cc765b79036dc2))

# [4.0.0](https://github.com/rownd/android/compare/3.2.0...4.0.0) (2025-11-18)


* BREAKING CHANGE: support android 16kb page size + dep updates (#68) ([6a7cef9](https://github.com/rownd/android/commit/6a7cef908992554ff8fc3bc91fb2c3f74360c5db)), closes [#68](https://github.com/rownd/android/issues/68)


### BREAKING CHANGES

* bump jvm target to 21
* remove unused client-side encryption

* chore: update connected check

* chore: remove encryption test

* chore: ensure tink is installed for jwt tests

* chore: test fixups

# [3.2.0](https://github.com/rownd/android/compare/3.1.2...3.2.0) (2025-10-27)


### Features

* allow disabling sign-in link behavior ([#66](https://github.com/rownd/android/issues/66)) ([cdf26ce](https://github.com/rownd/android/commit/cdf26ce25b0caaf92e1ae763a9b41dc358476f5d))

## [3.1.2](https://github.com/rownd/android/compare/3.1.1...3.1.2) (2025-05-07)

## [3.1.1](https://github.com/rownd/android/compare/3.1.0...3.1.1) (2025-04-20)


### Bug Fixes

* **instant:** option to force instant users to add an identity ([#64](https://github.com/rownd/android/issues/64)) ([a221760](https://github.com/rownd/android/commit/a2217600782da7f6c1b1da30b6a6a815c333261c))

# [3.1.0](https://github.com/rownd/android/compare/3.0.2...3.1.0) (2025-04-15)


### Features

* support for android instant apps ([#63](https://github.com/rownd/android/issues/63)) ([3a4a9e4](https://github.com/rownd/android/commit/3a4a9e40f3f1d591d1dc4ba576f70b61acfadac4))

## [3.0.2](https://github.com/rownd/android/compare/3.0.1...3.0.2) (2025-04-01)


### Bug Fixes

* **auth:** prevent crash when handling sign-in links ([7d667b0](https://github.com/rownd/android/commit/7d667b07309538ef839e56b50726d55d925d6654))

## [3.0.1](https://github.com/rownd/android/compare/3.0.0...3.0.1) (2025-03-31)


### Bug Fixes

* light/dark mode handling; use a map for event payloads ([#62](https://github.com/rownd/android/issues/62)) ([14ce94d](https://github.com/rownd/android/commit/14ce94d2f72e1f47e286a85094b7890f389dc34e))

# [3.0.0](https://github.com/rownd/android/compare/2.15.1...3.0.0) (2025-03-31)


### Bug Fixes

* play services improvements; network client enhancements; bottom sheet behaviors ([#61](https://github.com/rownd/android/issues/61)) ([3b7160d](https://github.com/rownd/android/commit/3b7160d548f11cd3343ad5d01ea9674425836f1e))

## [2.15.1](https://github.com/rownd/android/compare/2.15.0...2.15.1) (2025-03-22)


### Bug Fixes

* **state:** prevent crash when state is unparseable ([#60](https://github.com/rownd/android/issues/60)) ([fc25b6b](https://github.com/rownd/android/commit/fc25b6b838b04c6cb174739ea9924572cd0bdcd4))

# [2.15.0](https://github.com/rownd/android/compare/2.14.0...2.15.0) (2025-02-12)


### Features

* support for signing a user out of all sessions ([#58](https://github.com/rownd/android/issues/58)) ([031cc00](https://github.com/rownd/android/commit/031cc00d2f96611d7338fd6dcc10633fa02bd093))

# [2.14.0](https://github.com/rownd/android/compare/2.13.3...2.14.0) (2025-01-17)

## [2.13.3](https://github.com/rownd/android/compare/2.13.2...2.13.3) (2024-11-14)


### Bug Fixes

* **pkg:** add missing minification rules ([f320ba6](https://github.com/rownd/android/commit/f320ba65e134b03829711461253383d55e53f884))
* **store:** regression/crash caused by updates to androidx.datastore ([b680c70](https://github.com/rownd/android/commit/b680c70c1b6fdf96ffd7e9ae390db89cd48d6253))

## [2.13.2](https://github.com/rownd/android/compare/2.13.1...2.13.2) (2024-11-08)


### Bug Fixes

* **pkg:** include minification rules in aar ([340fd4c](https://github.com/rownd/android/commit/340fd4cc34c014693b7d8705c2c323c117a24029))

## [2.13.1](https://github.com/rownd/android/compare/2.13.0...2.13.1) (2024-11-07)


### Bug Fixes

* **pkg:** bad telemetry package ref ([ef5e9cf](https://github.com/rownd/android/commit/ef5e9cf3dcef6474d51fcbd7f690ac7ec8578da2))

# [2.13.0](https://github.com/rownd/android/compare/2.12.1...2.13.0) (2024-10-29)


### Bug Fixes

* **google:** handle supervised users not supported by credential manager ([60e629a](https://github.com/rownd/android/commit/60e629a6a65385982a756fe025b81debb9861d5e))
* **otel:** update aar build approach ([4c50d2a](https://github.com/rownd/android/commit/4c50d2af114d5c1573a49d2617ed057bba3fbba9))


### Features

* **otel:** initial telemetry support ([809a748](https://github.com/rownd/android/commit/809a74888db6e835bad8aa07050a4693708e23ae))

## [2.12.1](https://github.com/rownd/android/compare/2.12.0...2.12.1) (2024-08-21)


### Bug Fixes

* **google:** handle case where user has disabled google sign-in prompts ([b46c687](https://github.com/rownd/android/commit/b46c687da4a2e3f9bd41a6cb36b275d27ce34bef))

# [2.12.0](https://github.com/rownd/android/compare/2.10.1...2.12.0) (2024-08-02)


### Bug Fixes

* bump version number ([87f3ff9](https://github.com/rownd/android/commit/87f3ff92a83426a9ab04280ee1c5016d18a0ac84))
* **hub:** show correct page after multiple loads ([2632c19](https://github.com/rownd/android/commit/2632c1902eb56238c3263a7c238595ac2eb34d11))
* **hub:** stale sheet load ([ea8ae2c](https://github.com/rownd/android/commit/ea8ae2c645bd8bc4ed80df8769f7c09b29939746))
* lowercase passkey api classes ([c3b57ca](https://github.com/rownd/android/commit/c3b57cab5febac59475c08565e886255786afd1a))


### Features

* add authenticated check for passkey registration ([c821632](https://github.com/rownd/android/commit/c821632d0ca8aa3ec880c1ac08b1957f73dd4a0d))
* **auth:** update deps to use androidx.credentialmanager ([#55](https://github.com/rownd/android/issues/55)) ([ba39172](https://github.com/rownd/android/commit/ba39172b1803d3730858e5c2877b1620b3cd9efd))
* improve passkey sdk apis ([4637567](https://github.com/rownd/android/commit/463756750bb5909cce2091b6fdfba697888be4ea))

## [2.10.1](https://github.com/rownd/android/compare/2.10.0...2.10.1) (2024-06-25)


### Bug Fixes

* add user api for get and set ([33c5ee7](https://github.com/rownd/android/commit/33c5ee751071a5040573dc60c518be7dbb40ac55))

# [2.10.0](https://github.com/rownd/android/compare/2.9.1...2.10.0) (2024-06-25)


### Features

* add is loading param for user domain state ([#51](https://github.com/rownd/android/issues/51)) ([9356b7b](https://github.com/rownd/android/commit/9356b7b64c6d462ec96f7f72bd75018edbfb2d15))

## [2.9.1](https://github.com/rownd/android/compare/2.9.0...2.9.1) (2024-05-30)


### Bug Fixes

* **events:** bad event names and user types in serialization ([8e5a090](https://github.com/rownd/android/commit/8e5a090c1a9634cd8ee4c04960f1dc413b7b071b))

# [2.9.0](https://github.com/rownd/android/compare/2.8.0...2.9.0) (2024-05-25)


### Bug Fixes

* **build:** support for android api 26+ ([87d8e6c](https://github.com/rownd/android/commit/87d8e6c176528cca2ff6b519050b7abcd7cc85e0))


### Features

* **events:** emit events that occur during the auth lifecycle ([#50](https://github.com/rownd/android/issues/50)) ([4fa8b89](https://github.com/rownd/android/commit/4fa8b89ebfb8347a75345c41d8d61863f12ce209))

# [2.8.0](https://github.com/rownd/android/compare/2.7.0...2.8.0) (2024-04-25)


### Bug Fixes

* add mutablestateof to remember { class } ([bff0b27](https://github.com/rownd/android/commit/bff0b27415042236f9df4567e4d2244969e1f6a9))


### Features

* add shimmy to bottom sheet ([#48](https://github.com/rownd/android/issues/48)) ([d28e89c](https://github.com/rownd/android/commit/d28e89c7c7910b0ce83e0280d648ae97d546d434))
* suppress RememberReturnType lint rule ([fef54ea](https://github.com/rownd/android/commit/fef54ea71197125a86096cf30504cd0276ee7c84))

# [2.7.0](https://github.com/rownd/android/compare/2.6.7...2.7.0) (2024-04-11)

## [2.6.7](https://github.com/rownd/android/compare/2.6.6...2.6.7) (2024-02-12)


### Bug Fixes

* **users:** prevent refreshing user record when in background ([#46](https://github.com/rownd/android/issues/46)) ([59c82a6](https://github.com/rownd/android/commit/59c82a6ae0d0245723c5c7d472edb5f6b9c2480a))

## [2.6.6](https://github.com/rownd/android/compare/2.6.5...2.6.6) (2024-01-24)


### Bug Fixes

* added a null check for Context ([aa79a1c](https://github.com/rownd/android/commit/aa79a1c2700c12f2a2a72cb06d04e814e8e90e21))
* prevent google sign in hints that are not active gmail accounts ([7181bc6](https://github.com/rownd/android/commit/7181bc60bae93c7bd3738a91b74a143289df7e6c))

## [2.6.5](https://github.com/rownd/android/compare/2.6.4...2.6.5) (2024-01-23)


### Bug Fixes

* removed comma ([bcc0d8f](https://github.com/rownd/android/commit/bcc0d8f3d5f4edb802b4171fc63e3be27ca17af1))


### Features

* pass down google sign-in hint ([3416fb0](https://github.com/rownd/android/commit/3416fb014d0bdd75ee0bca07e731c082ffdcbf73))

## [2.6.4](https://github.com/rownd/android/compare/2.6.3...2.6.4) (2024-01-18)


### Bug Fixes

* **boot:** refresh token request might throw ([345b87e](https://github.com/rownd/android/commit/345b87ec0969c1b1856a3efd9b5528a2e7ffdf7d))

## [2.6.3](https://github.com/rownd/android/compare/2.6.2...2.6.3) (2023-12-13)


### Bug Fixes

* enforce dark/light background from appConfig ([#43](https://github.com/rownd/android/issues/43)) ([62aedf7](https://github.com/rownd/android/commit/62aedf759b046ca419ed3d999a872bd4ae76d41b))
* updated package-lock.json ([b64ea80](https://github.com/rownd/android/commit/b64ea8005271ddaa297355d80d91eef80b5ab930))

## [2.6.2](https://github.com/rownd/android/compare/2.6.1...2.6.2) (2023-09-22)


### Bug Fixes

* **errors:** log vs. throwing errors when ux would be degraded ([#41](https://github.com/rownd/android/issues/41)) ([cd338b4](https://github.com/rownd/android/commit/cd338b47ad1dc413b9383c78b86cb932b8415c16))

## [2.6.1](https://github.com/rownd/android/compare/2.6.0...2.6.1) (2023-09-08)

# [2.6.0](https://github.com/rownd/android/compare/2.5.0...2.6.0) (2023-06-12)


### Bug Fixes

* postSignInRedirect not recommended ([a918130](https://github.com/rownd/android/commit/a918130f51aa09dd632071eef0aa7e62bf47e621))


### Features

* **auth:** support direct sign-in as guest ([7008c47](https://github.com/rownd/android/commit/7008c470fd159816ed065b0b15340dcccb6ed3f7))
* included passkey and intent ([0aeab7d](https://github.com/rownd/android/commit/0aeab7d68e4f0c515881f3a91dae0e5f6e950185))
* **passkeys:** initial support ([#34](https://github.com/rownd/android/issues/34)) ([1fd866e](https://github.com/rownd/android/commit/1fd866e067582c270a8f658c5b656b0758a13708))

# [2.5.0](https://github.com/rownd/android/compare/2.4.2...2.5.0) (2023-02-09)


### Features

* **auth:** support sign up intent ([#31](https://github.com/rownd/android/issues/31)) ([4ddf4b9](https://github.com/rownd/android/commit/4ddf4b9a482bd53a96902dac259b7b2c60e7a522))

## [2.4.2](https://github.com/rownd/android/compare/2.4.1...2.4.2) (2023-02-09)


### Bug Fixes

* clear authenticatedApi client on signout ([#33](https://github.com/rownd/android/issues/33)) ([3efbc1c](https://github.com/rownd/android/commit/3efbc1c6a718cb43e89d419ab47599f23fdb823e))

## [2.4.1](https://github.com/rownd/android/compare/2.4.0...2.4.1) (2023-01-26)


### Bug Fixes

* added a default to the postSignInRedirect matching ios ([af0003d](https://github.com/rownd/android/commit/af0003de29f13c12bd4447ce7bf767fcd9bbf942))

# [2.4.0](https://github.com/rownd/android/compare/2.3.2...2.4.0) (2023-01-19)


### Features

* add google one tap ([#26](https://github.com/rownd/android/issues/26)) ([14321e5](https://github.com/rownd/android/commit/14321e597c59fe20041546396ebdbddf85ebfabe))
* **auth:** support third-party token exchange ([#28](https://github.com/rownd/android/issues/28)) ([91a09e0](https://github.com/rownd/android/commit/91a09e01fb21eff43e043995a005db2587f980df))