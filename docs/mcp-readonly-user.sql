-- Read-only SQL login for the Claude Code MCP server "infinity-lis-db" (.mcp.json, dbhub.toml).
-- Change the password and the database names before running. Run as a sysadmin.

USE [master];
GO
CREATE LOGIN [lis_mcp_ro] WITH PASSWORD = N'CHANGE_ME_Strong#Password1', CHECK_POLICY = ON;
GO

-- Run this block once per database listed in dbhub.toml.
USE [infinity-lis-astm-stage];
GO
CREATE USER [lis_mcp_ro] FOR LOGIN [lis_mcp_ro];
GO
ALTER ROLE [db_datareader] ADD MEMBER [lis_mcp_ro];   -- SELECT on all tables and views
GRANT VIEW DEFINITION TO [lis_mcp_ro];                -- read procedure/view/function source
DENY INSERT, UPDATE, DELETE, EXECUTE TO [lis_mcp_ro]; -- no writes, no procedures
GO

-- Optional: keep patient-identifying tables out of reach, e.g.
-- DENY SELECT ON OBJECT::dbo.<TableName> TO [lis_mcp_ro];
