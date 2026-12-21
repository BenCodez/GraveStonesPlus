set -euo pipefail
out="$RUNNER_TEMP/graves-live"
mkdir -p "$out/classes"
api=$(find ~/.m2/repository/org/spigotmc/spigot-api/26.2-R0.1-SNAPSHOT -name '*-SNAPSHOT.jar' -print -quit)
test -f "$api"
plugin=GraveStonesPlus/target/GraveStonesPlus.jar
unzip -tq "$plugin"
# Snapshot coordinates alone do not identify the embedded AdvancedCore build.
if metadata=$(unzip -p "$plugin" advancedcoreversion.yml 2>/dev/null); then
    echo "Bundled AdvancedCore"
    awk '/^(version|time|buildnumber):/ {print}' <<< "$metadata"
else
    echo "AdvancedCore build metadata unavailable"
fi
javac --release 21 -proc:none -classpath "$api:$plugin" -d "$out/classes" ci/live/src/test/java/com/bencodez/gravestonesplus/tests/live/*.java
jar cf "$out/LiveProbe.jar" -C "$out/classes" . -C ci/live plugin.yml
mkdir -p "$out/economy"
javac --release 21 -proc:none -classpath "$api" -d "$out/economy" \
    ci/live/economy/src/test/java/net/milkbowl/vault/economy/Economy.java \
    ci/live/economy/src/test/java/com/bencodez/gravestonesplus/tests/live/economy/ProbeEconomy.java
jar cf "$out/ProbeEconomy.jar" -C "$out/economy" . -C ci/live/economy plugin.yml
