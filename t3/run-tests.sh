#!/usr/bin/env bash
set -euo pipefail
repo_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo_dir"
mode=${1:-all}
evidence_dir=${T3_EVIDENCE_DIR:-"$repo_dir/t3/execution"}
mkdir -p "$evidence_dir"
common=(-B -ntp -Dcheck.skip-dependency=true -Dcheck.skip-dependency-scope=true -Dcheck.skip-dependency-versions=true -Dcheck.skip-duplicate-finder=true -Dcheck.skip-enforcer=true -Dcheck.skip-rat=true -Dcheck.skip-spotbugs=true)
if [[ -n ${T3_MAVEN_REPO:-} ]]; then
    common+=("-Dmaven.repo.local=$T3_MAVEN_REPO")
fi
run_maven() {
    local label=$1
    shift
    printf '%s\n' "Running $label"
    printf '%q ' mvn "${common[@]}" "$@" > "$evidence_dir/$label.command"
    printf '\n' >> "$evidence_dir/$label.command"
    mvn "${common[@]}" "$@" 2>&1 | tee "$evidence_dir/$label.log"
}
save_reports() {
    local module=$1
    local label=$2
    mkdir -p "$evidence_dir/$label"
    cp "$module"/target/surefire-reports/TEST-*.xml "$evidence_dir/$label/"
    cp "$module/target/surefire-reports/testng-results.xml" "$evidence_dir/$label/"
}
case "$mode" in
    build)
        run_maven build -pl profiles/killbill -am install -DskipTests
        ;;
    unit)
        run_maven unit -pl invoice '-Dtest=TestT3CreditTransferUnit,TestT3CreditAccountingUnit' test
        save_reports invoice unit
        ;;
    integration)
        run_maven integration -pl invoice -Ph2 -Dtest=TestT3CreditTransferIntegration test
        save_reports invoice integration
        ;;
    system)
        run_maven system -pl profiles/killbill -Ph2 -Dtest=TestT3CreditTransferSystem test
        save_reports profiles/killbill system
        ;;
    regression)
        run_maven regression-invoice -pl invoice -Ph2 '-Dtest=TestCBADaoUnit,TestInvoiceDateUtils,TestDefaultInvoiceUserApi' test
        save_reports invoice regression-invoice
        run_maven regression-system -pl profiles/killbill -Ph2 '-Dtest=TestInvoice#testInvoiceTransferCreditToParentAccount+testInvoiceTransferCreditAccountNoParent+testInvoiceTransferCreditAccountNoCredit' test
        save_reports profiles/killbill regression-system
        ;;
    coverage)
        run_maven coverage -pl invoice -Ph2 '-Dtest=TestT3*' '-DsurefireArgLine=@{argLine} -Xmx1024m --add-opens java.base/java.lang=ALL-UNNAMED' -Djacoco.append=false org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent test org.jacoco:jacoco-maven-plugin:0.8.12:report
        save_reports invoice coverage
        cp invoice/target/site/jacoco/jacoco.xml "$evidence_dir/coverage/"
        ;;
    all)
        bash "$0" build
        bash "$0" unit
        bash "$0" integration
        bash "$0" system
        bash "$0" regression
        bash "$0" coverage
        ;;
    *)
        printf '%s\n' 'Usage: bash t3/run-tests.sh {build|unit|integration|system|regression|coverage|all}' >&2
        exit 2
        ;;
esac
