-- Read-only SQL login for the Claude Code MCP server "infinity-lis-db" (.mcp.json, dbhub.toml).
-- Server: 192.168.20.123 (local). Databases: infinity-lis-astm-dev, infinity-lis-master,
-- infinity-lis-shard-1. Change the password before running
-- and put the same value in the LIS_MCP_DB_PASSWORD environment variable (see dbhub.toml). Run as a sysadmin. Safe to re-run.

USE [master];
GO
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = N'lis_mcp_ro')
    CREATE LOGIN [lis_mcp_ro] WITH PASSWORD = N'CHANGE_ME_Strong#Password1',
        CHECK_POLICY = ON, DEFAULT_DATABASE = [infinity-lis-astm-dev];
GO

-- ---------- 1. infinity-lis-astm-dev ----------
USE [infinity-lis-astm-dev];
GO
IF NOT EXISTS (SELECT 1 FROM sys.database_principals WHERE name = N'lis_mcp_ro')
    CREATE USER [lis_mcp_ro] FOR LOGIN [lis_mcp_ro];
ALTER ROLE [db_datareader] ADD MEMBER [lis_mcp_ro];   -- SELECT on all tables and views
GRANT VIEW DEFINITION TO [lis_mcp_ro];                -- read procedure/view/function source
DENY INSERT, UPDATE, DELETE, ALTER, EXECUTE TO [lis_mcp_ro]; -- no writes, no DDL, no procedures
GO

-- ---------- 2. infinity-lis-master ----------
USE [infinity-lis-master];
GO
IF NOT EXISTS (SELECT 1 FROM sys.database_principals WHERE name = N'lis_mcp_ro')
    CREATE USER [lis_mcp_ro] FOR LOGIN [lis_mcp_ro];
ALTER ROLE [db_datareader] ADD MEMBER [lis_mcp_ro];
GRANT VIEW DEFINITION TO [lis_mcp_ro];
DENY INSERT, UPDATE, DELETE, ALTER, EXECUTE TO [lis_mcp_ro];
GO

-- ---------- 3. infinity-lis-shard-1 ----------
USE [infinity-lis-shard-1];
GO
IF NOT EXISTS (SELECT 1 FROM sys.database_principals WHERE name = N'lis_mcp_ro')
    CREATE USER [lis_mcp_ro] FOR LOGIN [lis_mcp_ro];
ALTER ROLE [db_datareader] ADD MEMBER [lis_mcp_ro];
GRANT VIEW DEFINITION TO [lis_mcp_ro];
DENY INSERT, UPDATE, DELETE, ALTER, EXECUTE TO [lis_mcp_ro];
GO

-- Optional: keep patient-identifying tables out of reach, e.g.
-- DENY SELECT ON OBJECT::dbo.<TableName> TO [lis_mcp_ro];

-- Check: should list the three databases with db_datareader.
-- EXECUTE AS LOGIN = 'lis_mcp_ro'; SELECT name FROM sys.databases WHERE HAS_DBACCESS(name) = 1; REVERT;
