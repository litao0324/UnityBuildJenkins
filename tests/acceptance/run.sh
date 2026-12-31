#!/bin/bash
# Run from a Jenkins node with the controller's unpacked WAR and plugins.
set -eu
cd "$(dirname "$0")/../.."
home="${JENKINS_HOME:-$HOME/.jenkins}"
cp="$home/war/WEB-INF/lib/*:$home/war/executable/*"
for plugin in workflow-cps script-security jackson2-api snakeyaml-api; do
    cp="$cp:$home/plugins/$plugin/WEB-INF/lib/*"
done
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$cp" groovy.ui.GroovyMain tests/acceptance/run.groovy
