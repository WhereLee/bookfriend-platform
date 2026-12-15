#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

query() {
  docker compose exec -T mysql sh -c '
    mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B foundation -e "$1"
  ' sh "$1"
}

active_dups=$(query "SELECT COUNT(*) FROM (SELECT order_id FROM pay_payments WHERE status IN ('INITIATED','PAYING') GROUP BY order_id HAVING COUNT(*) > 1) x;")
callback_dups=$(query "SELECT COUNT(*) FROM (SELECT payment_no, external_txn_id FROM pay_callbacks GROUP BY payment_no, external_txn_id HAVING COUNT(*) > 1) x;")
callback_external_dups=$(query "SELECT COUNT(*) FROM (SELECT external_txn_id FROM pay_callbacks GROUP BY external_txn_id HAVING COUNT(*) > 1) x;")
unapplied_callbacks=$(query "SELECT COUNT(*) FROM pay_callbacks WHERE applied = FALSE;")
legacy_nulls=$(query "SELECT CONCAT((SELECT COUNT(*) FROM ord_orders WHERE request_hash IS NULL), ',', (SELECT COUNT(*) FROM pay_payments WHERE request_hash IS NULL), ',', (SELECT COUNT(*) FROM pay_refunds WHERE request_hash IS NULL), ',', (SELECT COUNT(*) FROM qt_reservations WHERE request_hash IS NULL));")

echo "duplicate_active_payments=$active_dups"
echo "duplicate_callback_keys=$callback_dups"
echo "duplicate_external_txn_ids=$callback_external_dups"
echo "unapplied_callbacks=$unapplied_callbacks"
echo "legacy_null_request_hash(orders,payments,refunds,reservations)=$legacy_nulls"

failed=0
if [[ "$active_dups" != "0" ]]; then
  echo "BLOCK: duplicate active payments exist; resolve before deploying V21+ constraints" >&2
  failed=1
fi
if [[ "$callback_dups" != "0" ]]; then
  echo "BLOCK: duplicate callback keys exist; quarantine and resolve before deployment" >&2
  failed=1
fi
if [[ "$callback_external_dups" != "0" ]]; then
  echo "BLOCK: duplicate external_txn_id values exist in pay_callbacks; resolve before deployment" >&2
  failed=1
fi
if [[ "$unapplied_callbacks" != "0" ]]; then
  echo "BLOCK: unapplied callback rows exist without a verified recovery path; audit manually" >&2
  failed=1
fi
if [[ "$failed" != "0" ]]; then
  exit 1
fi
echo "preflight ok; run scripts/backup.sh before applying migrations"
