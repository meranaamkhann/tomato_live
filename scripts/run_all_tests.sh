#!/bin/sh
# Starts a fresh in-memory server and runs every test. Run from the project root.
set -e
javac -d out src/tomato/*.java
java -Doffer.ms=200 -Dsilent.ms=1000 -cp out tomato.RaceTest
export JWT_SECRET=test WEBHOOK_SECRET=whsec_aiopen_r2_test EVAL_ENABLED=true
cd scripts
for t in security_test contract_test test simulate; do
  (cd ..; java -cp out tomato.Main >/dev/null 2>&1 & echo $! > /tmp/tomato.pid); sleep 2
  python3 $t.py || { kill $(cat /tmp/tomato.pid); exit 1; }
  kill $(cat /tmp/tomato.pid); sleep 1
done
(cd ..; java -cp out tomato.Main >/dev/null 2>&1 & echo $! > /tmp/tomato.pid); sleep 2
node demo_page_test.mjs || { kill $(cat /tmp/tomato.pid); exit 1; }
kill $(cat /tmp/tomato.pid)
echo "EVERYTHING PASSED"
