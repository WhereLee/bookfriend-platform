#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

preflight_db="${BOOKFRIEND_PREFLIGHT_MYSQL_DATABASE:-foundation}"

if [[ -n "${BOOKFRIEND_PREFLIGHT_MYSQL_CONTAINER:-}" ]]; then
  query() {
    docker exec -i \
      -e "MYSQL_ROOT_PASSWORD=${BOOKFRIEND_PREFLIGHT_MYSQL_ROOT_PASSWORD:-}" \
      -e "PREFLIGHT_DB=${preflight_db}" \
      "$BOOKFRIEND_PREFLIGHT_MYSQL_CONTAINER" sh -c '
        mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B "$PREFLIGHT_DB" -e "$1"
      ' sh "$1"
  }
else
  query() {
    docker compose exec -T -e "PREFLIGHT_DB=${preflight_db}" mysql sh -c '
      mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B "$PREFLIGHT_DB" -e "$1"
    ' sh "$1"
  }
fi

table_exists() {
  query "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = '$1';"
}

column_exists() {
  query "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = '$1' AND column_name = '$2';"
}

failed=0

block() {
  echo "BLOCK: $1" >&2
  failed=1
}

warn() {
  echo "WARN: $1" >&2
}

# Baseline checks: valid on both pre-V27 and post-V28 schemas.
active_dups=$(query "SELECT COUNT(*) FROM (SELECT order_id FROM pay_payments WHERE status IN ('INITIATED','PAYING') GROUP BY order_id HAVING COUNT(*) > 1) x;")
callback_dups=$(query "SELECT COUNT(*) FROM (SELECT payment_no, external_txn_id FROM pay_callbacks GROUP BY payment_no, external_txn_id HAVING COUNT(*) > 1) x;")
callback_external_dups=$(query "SELECT COUNT(*) FROM (SELECT external_txn_id FROM pay_callbacks GROUP BY external_txn_id HAVING COUNT(*) > 1) x;")
legacy_nulls=$(query "SELECT CONCAT((SELECT COUNT(*) FROM ord_orders WHERE request_hash IS NULL), ',', (SELECT COUNT(*) FROM pay_payments WHERE request_hash IS NULL), ',', (SELECT COUNT(*) FROM pay_refunds WHERE request_hash IS NULL), ',', (SELECT COUNT(*) FROM qt_reservations WHERE request_hash IS NULL));")

echo "duplicate_active_payments=$active_dups"
echo "duplicate_callback_keys=$callback_dups"
echo "duplicate_external_txn_ids=$callback_external_dups"
echo "legacy_null_request_hash(orders,payments,refunds,reservations)=$legacy_nulls"

if [[ "$active_dups" != "0" ]]; then
  block "duplicate active payments exist; resolve before deploying V21+ constraints"
fi
if [[ "$callback_dups" != "0" ]]; then
  block "duplicate callback keys exist; quarantine and resolve before deployment"
fi
if [[ "$callback_external_dups" != "0" ]]; then
  block "duplicate external_txn_id values exist in pay_callbacks; resolve before deployment"
fi

# Detect V27/V28 schema objects so the same script can run before and after migrations.
payment_channel=$(column_exists pay_payments channel_payment_no)
refund_channel=$(column_exists pay_refunds channel_refund_no)
callback_status=$(column_exists pay_callbacks status)
callback_verified=$(column_exists pay_callbacks verified)
callback_payload=$(column_exists pay_callbacks raw_payload)
recon_table=$(table_exists mockpay_recon_reports)
flyway_table=$(table_exists flyway_schema_history)

has_inbox=0
if [[ "$callback_status" == "1" && "$callback_verified" == "1" && "$callback_payload" == "1" ]]; then
  has_inbox=1
fi

echo "schema.pay_payments.channel_columns=$payment_channel"
echo "schema.pay_refunds.channel_columns=$refund_channel"
echo "schema.pay_callbacks.inbox_columns(status,verified,raw_payload)=$callback_status,$callback_verified,$callback_payload"
echo "schema.mockpay_recon_reports=$recon_table"

if [[ "$flyway_table" == "1" ]]; then
  v27_applied=$(query "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '27' AND success = TRUE;")
  v28_applied=$(query "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '28' AND success = TRUE;")
  echo "flyway_v27_applied=$v27_applied"
  echo "flyway_v28_applied=$v28_applied"
fi

# Callback inbox: old schema keeps the applied=FALSE gate; new schema distinguishes
# verified DEAD rows (blocking), stale in-flight backlog (warning) and legacy rows (warning).
if [[ "$has_inbox" == "1" ]]; then
  unapplied_callbacks=$(query "SELECT COUNT(*) FROM pay_callbacks WHERE verified = TRUE AND status IN ('RECEIVED','RETRY','PROCESSING','DEAD');")
  dead_verified_callbacks=$(query "SELECT COUNT(*) FROM pay_callbacks WHERE verified = TRUE AND status = 'DEAD';")
  stale_unprocessed_callbacks=$(query "SELECT COUNT(*) FROM pay_callbacks WHERE verified = TRUE AND status IN ('RECEIVED','RETRY','PROCESSING') AND received_at < UTC_TIMESTAMP(3) - INTERVAL 10 MINUTE;")
  legacy_unverified_callbacks=$(query "SELECT COUNT(*) FROM pay_callbacks WHERE verified = FALSE AND raw_payload IS NULL;")
  legacy_unverified_dead_callbacks=$(query "SELECT COUNT(*) FROM pay_callbacks WHERE verified = FALSE AND raw_payload IS NULL AND status = 'DEAD';")

  echo "unapplied_callbacks=$unapplied_callbacks"
  echo "dead_verified_callbacks=$dead_verified_callbacks"
  echo "stale_unprocessed_callbacks=$stale_unprocessed_callbacks"
  echo "legacy_unverified_callbacks=$legacy_unverified_callbacks"
  echo "legacy_unverified_dead_callbacks=$legacy_unverified_dead_callbacks"

  if [[ "$dead_verified_callbacks" != "0" ]]; then
    block "verified DEAD callbacks exist; replay or resolve them manually before deployment"
  fi
  if [[ "$stale_unprocessed_callbacks" != "0" ]]; then
    warn "verified callbacks older than 10 minutes are still pending; check the callback worker before deployment"
  fi
  if [[ "$legacy_unverified_callbacks" != "0" ]]; then
    warn "legacy unverified callbacks exist (verified=false/raw_payload null, dead=$legacy_unverified_dead_callbacks); read-only audit, not auto-processed; review scripts/check-v23-callbacks.sql"
  fi
else
  unapplied_callbacks=$(query "SELECT COUNT(*) FROM pay_callbacks WHERE applied = FALSE;")
  echo "unapplied_callbacks=$unapplied_callbacks"
  if [[ "$unapplied_callbacks" != "0" ]]; then
    block "unapplied callback rows exist without a verified recovery path; audit manually"
  fi
fi

callback_amount=$(column_exists pay_callbacks amount_cents)
callback_state=$(column_exists pay_callbacks callback_status)
if [[ "$callback_amount" == "1" && "$callback_state" == "1" ]]; then
  incomplete_legacy_callbacks=$(query "SELECT COUNT(*) FROM pay_callbacks WHERE amount_cents IS NULL OR callback_status IS NULL;")
  echo "incomplete_legacy_callbacks=$incomplete_legacy_callbacks"
  if [[ "$incomplete_legacy_callbacks" != "0" ]]; then
    warn "incomplete legacy callback rows exist (read-only audit); review scripts/check-v23-callbacks.sql"
  fi
fi

if [[ "$payment_channel" == "1" ]]; then
  duplicate_channel_payment_no=$(query "SELECT COUNT(*) FROM (SELECT channel_payment_no FROM pay_payments WHERE channel_payment_no IS NOT NULL GROUP BY channel_payment_no HAVING COUNT(*) > 1) x;")
  active_payments_with_channel=$(query "SELECT COUNT(*) FROM pay_payments WHERE status IN ('INITIATED','PAYING') AND channel_payment_no IS NOT NULL;")
  active_payments_without_channel=$(query "SELECT COUNT(*) FROM pay_payments WHERE status IN ('INITIATED','PAYING') AND channel_payment_no IS NULL;")

  echo "duplicate_channel_payment_no=$duplicate_channel_payment_no"
  echo "active_payments_with_channel_no=$active_payments_with_channel"
  echo "active_payments_without_channel_no=$active_payments_without_channel"

  if [[ "$duplicate_channel_payment_no" != "0" ]]; then
    block "duplicate channel_payment_no values exist; resolve before deploying V27"
  fi
  if [[ "$active_payments_without_channel" != "0" ]]; then
    warn "active payments without channel_payment_no exist; channel sync should recover them after deployment"
  fi
fi

if [[ "$refund_channel" == "1" ]]; then
  duplicate_channel_refund_no=$(query "SELECT COUNT(*) FROM (SELECT channel_refund_no FROM pay_refunds WHERE channel_refund_no IS NOT NULL GROUP BY channel_refund_no HAVING COUNT(*) > 1) x;")
  refunds_in_flight_without_channel=$(query "SELECT COUNT(*) FROM pay_refunds WHERE status IN ('REQUESTED','PROCESSING','UNKNOWN') AND channel_refund_no IS NULL;")
  refunds_processing_without_channel=$(query "SELECT COUNT(*) FROM pay_refunds WHERE status = 'PROCESSING' AND channel_refund_no IS NULL;")
  refunds_unknown=$(query "SELECT COUNT(*) FROM pay_refunds WHERE status = 'UNKNOWN';")

  echo "duplicate_channel_refund_no=$duplicate_channel_refund_no"
  echo "refunds_in_flight_without_channel_no=$refunds_in_flight_without_channel"
  echo "refunds_processing_without_channel_no=$refunds_processing_without_channel"
  echo "refunds_unknown=$refunds_unknown"

  if [[ "$duplicate_channel_refund_no" != "0" ]]; then
    block "duplicate channel_refund_no values exist; resolve before deploying V27"
  fi
  if [[ "$refunds_processing_without_channel" != "0" ]]; then
    warn "PROCESSING refunds without channel_refund_no exist; verify refund dispatcher state"
  fi
  if [[ "$refunds_unknown" != "0" ]]; then
    warn "UNKNOWN refunds exist; verify channel refund query recovery and alerting after deployment"
  fi
fi

if [[ "$recon_table" == "1" ]]; then
  recon_report_count=$(query "SELECT COUNT(*) FROM mockpay_recon_reports;")
  recon_latest=$(query "SELECT COALESCE((SELECT status FROM mockpay_recon_reports ORDER BY id DESC LIMIT 1), 'NONE');")
  echo "mockpay_recon_reports=$recon_report_count"
  echo "mockpay_recon_latest=$recon_latest"
  if [[ "$recon_latest" == "MISMATCH" ]]; then
    warn "latest mockpay reconciliation report is MISMATCH; review /api/admin/payments/mockpay-recon/latest before deployment"
  fi
fi

unbilled_adjustments_table=$(table_exists wlt_unbilled_adjustments)
written_off_column=$(column_exists qt_usages written_off_credits)
if [[ "$unbilled_adjustments_table" == "1" && "$written_off_column" == "1" ]]; then
  writeoff_mismatch=$(query "SELECT COUNT(*) FROM (SELECT ((SELECT COALESCE(SUM(written_off_credits), 0) FROM qt_usages) - (SELECT COALESCE(SUM(amount_credits), 0) FROM wlt_unbilled_adjustments)) AS diff) t WHERE diff <> 0;")
  echo "unbilled_writeoff_mismatch=$writeoff_mismatch"
  if [[ "$writeoff_mismatch" != "0" ]]; then
    block "unbilled write-off ledger mismatch between qt_usages and wlt_unbilled_adjustments"
  fi
fi

if [[ "$failed" != "0" ]]; then
  echo "preflight failed; resolve BLOCK items before backup/deployment" >&2
  exit 1
fi
echo "preflight ok; run scripts/backup.sh before applying migrations"
