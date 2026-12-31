# Maintainer and AI-agent guide

GraveStonesPlus is a Bukkit/Paper/Folia plugin built on AdvancedCore. Its primary safety requirement is preserving every captured item and experience value exactly once through death, persistence, marker creation, interaction, claim, removal, expiration, reload, and restart.

## Build and verification

Requirements: JDK 21+ and Maven. The Maven project is in `GraveStonesPlus/`.

```shell
mvn -B -f GraveStonesPlus/pom.xml test
mvn -B -f GraveStonesPlus/pom.xml package
```

Confirm current CI and POM settings. Verify the fresh shaded JAR, actual test discovery, and `git diff --check`. Do not run deployment or developer-copy profiles for routine validation.

Shade takes only the AdvancedCore JAR, which already contains SimpleAPI and every library. Do not add those dependencies again: that bundles them twice. The POM filter leaves out libraries that GraveStonesPlus never calls. `PackagedArtifactTest` checks the finished JAR for its size, duplicate libraries, missing classes and script parsing. If it reports a removed class that is now needed, take that class out of the filter.

## Test package organization

Put Java test classes and reusable test helpers under `com.bencodez.gravestonesplus.tests`, using subpackages for related areas. Match the directories below `src/test/java` to the declared package. Keep new and moved tests in this namespace and update imports, resource lookups, reflection references, and build selectors when relocating them.

Preserve every existing test assertion and test discovery. Use a narrow test-only access helper when testing package-private implementation details; do not widen production APIs merely to move a test. Before finishing, verify the package declarations and run the required test/package build so the reorganization cannot silently drop coverage.

## Architecture and data ownership

- `GraveStonesPlus` owns plugin lifecycle, listener registration, commands, and storage initialization.
- `graves/Grave` represents live grave behavior and marker state.
- `storage/GravesConfig` is the serialized grave record.
- `storage/GraveStorageManager` selects and coordinates the configured backend.
- `storage/GraveLocations` owns YAML persistence.
- `storage/GravesMySQLTable` owns SQL persistence and identity.
- `events/` exposes cancellable interaction, claim, removal, and related API events.
- Configuration and resource files define material, ownership, protection, expiration, inventory, and persistence behavior.

A grave's identity and state transition must remain consistent across memory, world marker, YAML/MySQL storage, scheduled tasks, and exposed events.

## Grave lifecycle invariants

1. Capture eligible death drops and experience before destructive mutation, and record ownership/location/world identity without losing or duplicating values.
2. Do not remove items from the death event unless the grave state is safely established according to the configured failure policy.
3. Claim is exactly-once: concurrent clicks, double-clicks, retries, inventory overflow, event callbacks, disconnects, and storage failure must not duplicate or discard items/experience.
4. Persist the claim/removal transition in an order that is atomic or recoverable. Never advertise success while durable state still allows the same grave to be claimed again.
5. Preserve unclaimed contents when a player's inventory cannot accept everything. Make overflow/drop behavior explicit and test it.
6. Reload, disable, restart, world unload, chunk unload/load, marker destruction, explosion, piston/fluid behavior, expiration, and missing worlds must not orphan live graves or silently delete stored graves.
7. Respect ownership, permissions, protection windows, and cancellable API events at the final mutation boundary, not only when opening a GUI.
8. Keep Bukkit/world/entity/inventory access on the correct Bukkit or Folia execution context; keep SQL and filesystem work off server/region threads.
9. Use stable UUID/world/location identity and preserve legacy serialized records and database schemas through explicit migrations.
10. Optional integrations and marker implementations must remain guarded when dependencies, worlds, entities, or materials are unavailable.
11. Pending persisted markers retain exact-position destruction protection through archive and chunk admission without
    exposing claimable metadata or rewards. Queries run on the event/region owner, use the existing restoration index,
    and reject destroyed/removed records, wrong materials and successor identities. Deferred physics repair rechecks
    ownership. Deferred hologram cleanup must preserve any live grave's adopted display at the entity-owned cleanup boundary.

## Drop-in upgrade and compatibility contract

Treat compatibility as a release invariant for every new feature, refactor, fix, persistence change, configuration change, and dependency change. Unless the task explicitly says otherwise, a GraveStonesPlus upgrade must remain a **drop-in JAR replacement**: administrators replace the JAR and existing graves, configuration, storage, commands, permissions, and integrations continue working without manual migration steps.

That default contract means:

- Existing YAML configuration and grave records must remain readable. New keys must be optional, use safe defaults, and preserve established behavior when absent.
- Existing YAML/MySQL grave data, ownership, contents, experience, locations, expiration state, and identifiers must survive upgrades intact.
- Any required schema or serialized-data migration must be automatic, idempotent, restart-safe, and preserve every recoverable grave exactly once.
- Preserve commands, permissions, events, public/de-facto APIs, storage semantics, marker behavior, and optional integration behavior unless an explicit breaking change is authorized.
- Do not require administrators to delete/recreate graves, regenerate configs, run one-off conversion commands/scripts, manually alter databases, or coordinate dependency upgrades merely to retain existing functionality.
- AdvancedCore or optional integration changes must not become a hidden synchronized-upgrade requirement for otherwise compatible installations.
- Packaging changes must preserve the normal downloadable artifact and startup path without requiring extra runtime libraries unless explicitly requested.
- When a compatibility-preserving implementation is not practical, stop and surface the compatibility impact before implementing a breaking path unless the request explicitly permits it.

For compatibility-sensitive work, include regression coverage using prior configuration/persisted-state shapes as well as tests for the new behavior.

## Persistence and concurrency

Coordinate cache and backend updates. Snapshot mutable collections crossing threads; bound queues, retries, query results, serialized item sizes, and scheduled recovery work. Handle null/closed connections, executor rejection, cancellation, interruption, partial startup, rollback failure, and shutdown flushes explicitly.

Do not log database credentials, serialized inventories, player data, or unrestricted configuration. Validate configuration-derived paths, identifiers, materials, durations, and counts before use.

## Change and PR workflow

Keep changes focused. Before any commit, push, PR update, review reply, or other remote change, run focused checks, the full Maven package build, fresh-artifact inspection, and `git diff --check`; then inspect the complete base-to-HEAD diff. Before committing local work, also inspect the staged changes and every relevant intended unstaged or untracked change as one effective final patch.

For substantive work, obtain a fresh source-read-only review. The implementation agent verifies and fixes accepted findings, reruns validation, and obtains a new review of the updated snapshot. Do not reuse an old clean verdict after changes, and do not merge without explicit authorization.
