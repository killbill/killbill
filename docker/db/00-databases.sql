-- Runs once, when the MariaDB data volume is first created.
-- Development and CI credentials only: change them for any real deployment.
CREATE DATABASE IF NOT EXISTS killbill;
CREATE DATABASE IF NOT EXISTS kaui;
CREATE USER IF NOT EXISTS 'killbill'@'%' IDENTIFIED BY 'killbill';
GRANT ALL PRIVILEGES ON killbill.* TO 'killbill'@'%';
GRANT ALL PRIVILEGES ON kaui.* TO 'killbill'@'%';
FLUSH PRIVILEGES;
