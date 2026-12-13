#!/bin/sh
set -eu
: "${MVT_DIR:?Set MVT_DIR to the directory containing cached 14_x_y.pbf tiles}"
cd "$(dirname "$0")/../launcher"
status=0
rm -f app/build/test-results/testDebugUnitTest/TEST-dev.hizpo.launcher.RouteCorpusTest.xml
./gradlew testDebugUnitTest --tests dev.hizpo.launcher.RouteCorpusTest.benchmarkRealRoutes --rerun-tasks || status=$?
python3 - <<'PYTHON'
import pathlib, xml.etree.ElementTree as ET
p = pathlib.Path('app/build/test-results/testDebugUnitTest/TEST-dev.hizpo.launcher.RouteCorpusTest.xml')
if p.exists():
    root = ET.parse(p).getroot()
    print(root.findtext('system-out', default=''))
PYTHON
exit "$status"
