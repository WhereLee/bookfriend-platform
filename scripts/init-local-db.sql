-- Local development only. Never reuse these credentials for anything public.
-- Run as MySQL root: mysql -h 127.0.0.1 -P 3306 -uroot -proot < scripts/init-local-db.sql
-- Dedicated app user is scoped to the four gateway/virtualpay schemas; it cannot touch other databases.

CREATE DATABASE IF NOT EXISTS bookfriend_gateway
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS bookfriend_gateway_test
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS bookfriend_virtualpay
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS bookfriend_virtualpay_test
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE USER IF NOT EXISTS 'gateway_app'@'localhost' IDENTIFIED BY 'GatewayDev_2026';
CREATE USER IF NOT EXISTS 'gateway_app'@'127.0.0.1' IDENTIFIED BY 'GatewayDev_2026';
ALTER USER 'gateway_app'@'localhost' IDENTIFIED BY 'GatewayDev_2026';
ALTER USER 'gateway_app'@'127.0.0.1' IDENTIFIED BY 'GatewayDev_2026';

GRANT ALL PRIVILEGES ON bookfriend_gateway.* TO 'gateway_app'@'localhost';
GRANT ALL PRIVILEGES ON bookfriend_gateway.* TO 'gateway_app'@'127.0.0.1';
GRANT ALL PRIVILEGES ON bookfriend_gateway_test.* TO 'gateway_app'@'localhost';
GRANT ALL PRIVILEGES ON bookfriend_gateway_test.* TO 'gateway_app'@'127.0.0.1';
GRANT ALL PRIVILEGES ON bookfriend_virtualpay.* TO 'gateway_app'@'localhost';
GRANT ALL PRIVILEGES ON bookfriend_virtualpay.* TO 'gateway_app'@'127.0.0.1';
GRANT ALL PRIVILEGES ON bookfriend_virtualpay_test.* TO 'gateway_app'@'localhost';
GRANT ALL PRIVILEGES ON bookfriend_virtualpay_test.* TO 'gateway_app'@'127.0.0.1';

FLUSH PRIVILEGES;
