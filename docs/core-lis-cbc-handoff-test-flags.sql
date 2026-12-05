/* =====================================================================
   Test flags (from the Soft test set-up "Flags" tab)
   Companion script of docs/core-lis-cbc-handoff.md. Run in the shard database.
   Not executed by the author: review before running. Safe to run twice.

   MST_INF_TestFlagDefinition : one row per flag, per scope (TEST / PANEL)
   MST_INF_TestFlagMapping    : one row per test or panel and checked flag
   Unchecking a flag sets IsActive = 0; rows are never deleted.
   Needs SQL Server 2016 SP1 or later, compatibility level 130 or higher
   (CREATE OR ALTER, STRING_SPLIT).
   ===================================================================== */

IF OBJECT_ID('dbo.MST_INF_TestFlagDefinition', 'U') IS NULL
BEGIN
    CREATE TABLE dbo.MST_INF_TestFlagDefinition
    (
        TestFlagDefinitionId  INT IDENTITY(1,1) NOT NULL,
        TenantId              SMALLINT       NOT NULL,
        Scope                 VARCHAR(10)    NOT NULL,   -- TEST = individual test, PANEL = group test
        SoftFlagNo            VARCHAR(10)    NOT NULL,   -- number shown in Soft: '13a', '15'
        FlagCode              VARCHAR(60)    NOT NULL,   -- stable name used by code: AUTORESULT_DEFAULT
        Description           VARCHAR(200)   NOT NULL,   -- text shown in Soft
        DisplayOrder          SMALLINT       NULL,
        IsActive              TINYINT        NOT NULL CONSTRAINT DF_MST_INF_TestFlagDefinition_IsActive  DEFAULT ((1)),
        CreatedByUserID       INT            NULL,
        LastModifiedByUserID  INT            NULL,
        CreatedAt             DATETIME2      NOT NULL CONSTRAINT DF_MST_INF_TestFlagDefinition_CreatedAt DEFAULT (SYSUTCDATETIME()),
        UpdatedAt             DATETIME2      NOT NULL CONSTRAINT DF_MST_INF_TestFlagDefinition_UpdatedAt DEFAULT (SYSUTCDATETIME()),

        CONSTRAINT PK_MST_INF_TestFlagDefinition PRIMARY KEY CLUSTERED (TestFlagDefinitionId),
        CONSTRAINT CK_TestFlagDefinition_Scope CHECK (Scope IN ('TEST', 'PANEL')),
        CONSTRAINT UQ_MST_INF_TestFlagDefinition_Tenant_Scope_No   UNIQUE (TenantId, Scope, SoftFlagNo),
        CONSTRAINT UQ_MST_INF_TestFlagDefinition_Tenant_Scope_Code UNIQUE (TenantId, Scope, FlagCode)
    );
END
GO

IF OBJECT_ID('dbo.MST_INF_TestFlagMapping', 'U') IS NULL
BEGIN
    CREATE TABLE dbo.MST_INF_TestFlagMapping
    (
        TestFlagMappingId     INT IDENTITY(1,1) NOT NULL,
        TenantId              SMALLINT       NOT NULL,
        LocationId            SMALLINT       NOT NULL,
        TestCatalogId         INT            NOT NULL,   -- the test or the panel
        TestFlagDefinitionId  INT            NOT NULL,
        IsActive              TINYINT        NOT NULL CONSTRAINT DF_MST_INF_TestFlagMapping_IsActive  DEFAULT ((1)),  -- 1 = checked, 0 = unchecked
        CreatedByUserID       INT            NULL,
        LastModifiedByUserID  INT            NULL,
        CreatedAt             DATETIME2      NOT NULL CONSTRAINT DF_MST_INF_TestFlagMapping_CreatedAt DEFAULT (SYSUTCDATETIME()),
        UpdatedAt             DATETIME2      NOT NULL CONSTRAINT DF_MST_INF_TestFlagMapping_UpdatedAt DEFAULT (SYSUTCDATETIME()),

        CONSTRAINT PK_MST_INF_TestFlagMapping PRIMARY KEY CLUSTERED (TestFlagMappingId),
        CONSTRAINT UQ_MST_INF_TestFlagMapping_Tenant_Loc_Test_Flag
            UNIQUE (TenantId, LocationId, TestCatalogId, TestFlagDefinitionId),
        CONSTRAINT FK_TestFlagMapping_TestCatalog
            FOREIGN KEY (TestCatalogId) REFERENCES dbo.MST_INF_TestCatalog (TestCatalogID),
        CONSTRAINT FK_TestFlagMapping_TestFlagDefinition
            FOREIGN KEY (TestFlagDefinitionId) REFERENCES dbo.MST_INF_TestFlagDefinition (TestFlagDefinitionId)
    );
END
GO

-- "Which tests have flag X?" (order creation asks this for the autoresult flags)
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = 'IX_TestFlagMapping_Flag_Active'
               AND object_id = OBJECT_ID('dbo.MST_INF_TestFlagMapping'))
    CREATE NONCLUSTERED INDEX IX_TestFlagMapping_Flag_Active
        ON dbo.MST_INF_TestFlagMapping (TestFlagDefinitionId, IsActive)
        INCLUDE (TenantId, LocationId, TestCatalogId);
GO

/* =====================================================================
   1. Flag definition: insert or update
      @TestFlagDefinitionId NULL or 0 = insert, otherwise update that row.
      Returns the row id.
   ===================================================================== */
CREATE OR ALTER PROCEDURE dbo.usp_InsertUpdateTestFlagDefinition
    @TestFlagDefinitionId  INT = NULL,
    @TenantId              INT,
    @Scope                 VARCHAR(10),     -- TEST or PANEL
    @SoftFlagNo            VARCHAR(10),
    @FlagCode              VARCHAR(60),
    @Description           VARCHAR(200),
    @DisplayOrder          SMALLINT = NULL,
    @IsActive              TINYINT  = 1,
    @UserId                INT      = NULL
AS
BEGIN
    SET NOCOUNT ON;

    IF @Scope NOT IN ('TEST', 'PANEL')
        THROW 50001, 'Scope must be TEST or PANEL.', 1;

    IF EXISTS (SELECT 1 FROM dbo.MST_INF_TestFlagDefinition
               WHERE TenantId = @TenantId AND Scope = @Scope
                 AND (SoftFlagNo = @SoftFlagNo OR FlagCode = @FlagCode)
                 AND TestFlagDefinitionId <> ISNULL(@TestFlagDefinitionId, 0))
        THROW 50002, 'A flag with this number or code already exists for this scope.', 1;

    IF ISNULL(@TestFlagDefinitionId, 0) = 0
    BEGIN
        INSERT INTO dbo.MST_INF_TestFlagDefinition
               (TenantId, Scope, SoftFlagNo, FlagCode, Description, DisplayOrder, IsActive,
                CreatedByUserID, LastModifiedByUserID)
        VALUES (@TenantId, @Scope, @SoftFlagNo, @FlagCode, @Description, @DisplayOrder, @IsActive,
                @UserId, @UserId);

        SET @TestFlagDefinitionId = SCOPE_IDENTITY();
    END
    ELSE
    BEGIN
        UPDATE dbo.MST_INF_TestFlagDefinition
           SET Scope                = @Scope,
               SoftFlagNo           = @SoftFlagNo,
               FlagCode             = @FlagCode,
               Description          = @Description,
               DisplayOrder         = @DisplayOrder,
               IsActive             = @IsActive,
               LastModifiedByUserID = @UserId,
               UpdatedAt            = SYSUTCDATETIME()
         WHERE TestFlagDefinitionId = @TestFlagDefinitionId
           AND TenantId             = @TenantId;

        IF @@ROWCOUNT = 0
            THROW 50003, 'Flag definition not found for this tenant.', 1;
    END

    SELECT @TestFlagDefinitionId AS TestFlagDefinitionId;
END
GO

/* =====================================================================
   2. Flag definitions: read
      @Scope NULL = both scopes. @IncludeInactive 0 = active only.
   ===================================================================== */
CREATE OR ALTER PROCEDURE dbo.usp_GetTestFlagDefinitions
    @TenantId         INT,
    @Scope            VARCHAR(10) = NULL,
    @IncludeInactive  BIT = 0
AS
BEGIN
    SET NOCOUNT ON;

    SELECT  d.TestFlagDefinitionId,
            d.TenantId,
            d.Scope,
            d.SoftFlagNo,
            d.FlagCode,
            d.Description,
            d.DisplayOrder,
            d.IsActive,
            d.CreatedByUserID      AS CreatedByUserId,
            d.LastModifiedByUserID AS LastModifiedByUserId,
            d.CreatedAt,
            d.UpdatedAt
    FROM    dbo.MST_INF_TestFlagDefinition d
    WHERE   d.TenantId = @TenantId
      AND   (@Scope IS NULL OR d.Scope = @Scope)
      AND   (@IncludeInactive = 1 OR d.IsActive = 1)
    ORDER BY d.Scope, ISNULL(d.DisplayOrder, 32767), d.TestFlagDefinitionId;
END
GO

/* =====================================================================
   3. One flag of one test or panel: check or uncheck
      @IsChecked 1 = checked, 0 = unchecked (row stays, IsActive = 0).
      A TEST flag cannot be put on a panel, or a PANEL flag on a test.
   ===================================================================== */
CREATE OR ALTER PROCEDURE dbo.usp_InsertUpdateTestFlagMapping
    @TenantId              INT,
    @LocationId            INT,
    @TestCatalogId         INT,
    @TestFlagDefinitionId  INT,
    @IsChecked             BIT,
    @UserId                INT = NULL
AS
BEGIN
    SET NOCOUNT ON;

    DECLARE @CatalogScope VARCHAR(10) =
        (SELECT CASE WHEN tc.TestKind = 'Panel' THEN 'PANEL' ELSE 'TEST' END
         FROM dbo.MST_INF_TestCatalog tc
         WHERE tc.TestCatalogID = @TestCatalogId AND tc.TenantId = @TenantId);

    IF @CatalogScope IS NULL
        THROW 50011, 'Test not found for this tenant.', 1;

    IF NOT EXISTS (SELECT 1 FROM dbo.MST_INF_TestFlagDefinition
                   WHERE TestFlagDefinitionId = @TestFlagDefinitionId
                     AND TenantId = @TenantId AND Scope = @CatalogScope)
        THROW 50012, 'Flag not found, or it belongs to the other scope (TEST / PANEL).', 1;

    UPDATE dbo.MST_INF_TestFlagMapping
       SET IsActive             = @IsChecked,
           LastModifiedByUserID = @UserId,
           UpdatedAt            = SYSUTCDATETIME()
     WHERE TenantId             = @TenantId
       AND LocationId           = @LocationId
       AND TestCatalogId        = @TestCatalogId
       AND TestFlagDefinitionId = @TestFlagDefinitionId;

    IF @@ROWCOUNT = 0 AND @IsChecked = 1
        INSERT INTO dbo.MST_INF_TestFlagMapping
               (TenantId, LocationId, TestCatalogId, TestFlagDefinitionId, IsActive,
                CreatedByUserID, LastModifiedByUserID)
        VALUES (@TenantId, @LocationId, @TestCatalogId, @TestFlagDefinitionId, 1,
                @UserId, @UserId);
END
GO

/* =====================================================================
   4. All flags of one test or panel: save the whole Flags tab at once
      @CheckedFlagIds = comma separated TestFlagDefinitionId list, e.g. '3,7,12'.
      Flags in the list become checked; every other flag of the test is
      unchecked (IsActive = 0). An empty list unchecks everything.
   ===================================================================== */
CREATE OR ALTER PROCEDURE dbo.usp_InsertUpdateTestFlagsOnTestCatalogId
    @TenantId        INT,
    @LocationId      INT,
    @TestCatalogId   INT,
    @CheckedFlagIds  VARCHAR(MAX),
    @UserId          INT = NULL
AS
BEGIN
    SET NOCOUNT ON;
    SET XACT_ABORT ON;

    DECLARE @CatalogScope VARCHAR(10) =
        (SELECT CASE WHEN tc.TestKind = 'Panel' THEN 'PANEL' ELSE 'TEST' END
         FROM dbo.MST_INF_TestCatalog tc
         WHERE tc.TestCatalogID = @TestCatalogId AND tc.TenantId = @TenantId);

    IF @CatalogScope IS NULL
        THROW 50011, 'Test not found for this tenant.', 1;

    DECLARE @Checked TABLE (TestFlagDefinitionId INT PRIMARY KEY);

    INSERT INTO @Checked (TestFlagDefinitionId)
    SELECT DISTINCT TRY_CAST(LTRIM(RTRIM(s.value)) AS INT)
    FROM   STRING_SPLIT(ISNULL(@CheckedFlagIds, ''), ',') s
    WHERE  TRY_CAST(LTRIM(RTRIM(s.value)) AS INT) IS NOT NULL;

    IF EXISTS (SELECT 1 FROM @Checked c
               WHERE NOT EXISTS (SELECT 1 FROM dbo.MST_INF_TestFlagDefinition d
                                 WHERE d.TestFlagDefinitionId = c.TestFlagDefinitionId
                                   AND d.TenantId = @TenantId AND d.Scope = @CatalogScope))
        THROW 50012, 'The list holds a flag that does not exist or belongs to the other scope (TEST / PANEL).', 1;

    BEGIN TRANSACTION;

        -- existing rows: set to checked or unchecked, only where it changes
        UPDATE m
           SET m.IsActive             = CASE WHEN c.TestFlagDefinitionId IS NULL THEN 0 ELSE 1 END,
               m.LastModifiedByUserID = @UserId,
               m.UpdatedAt            = SYSUTCDATETIME()
        FROM   dbo.MST_INF_TestFlagMapping m
        LEFT JOIN @Checked c ON c.TestFlagDefinitionId = m.TestFlagDefinitionId
        WHERE  m.TenantId = @TenantId AND m.LocationId = @LocationId AND m.TestCatalogId = @TestCatalogId
          AND  m.IsActive <> CASE WHEN c.TestFlagDefinitionId IS NULL THEN 0 ELSE 1 END;

        -- flags checked for the first time
        INSERT INTO dbo.MST_INF_TestFlagMapping
               (TenantId, LocationId, TestCatalogId, TestFlagDefinitionId, IsActive,
                CreatedByUserID, LastModifiedByUserID)
        SELECT @TenantId, @LocationId, @TestCatalogId, c.TestFlagDefinitionId, 1, @UserId, @UserId
        FROM   @Checked c
        WHERE  NOT EXISTS (SELECT 1 FROM dbo.MST_INF_TestFlagMapping m
                           WHERE m.TenantId = @TenantId AND m.LocationId = @LocationId
                             AND m.TestCatalogId = @TestCatalogId
                             AND m.TestFlagDefinitionId = c.TestFlagDefinitionId);

    COMMIT TRANSACTION;
END
GO

/* =====================================================================
   5. Flags of one test or panel: read
      Returns every active flag of the test's scope with IsChecked,
      so the screen can draw the full checkbox list.
      @CheckedOnly 1 = only the checked flags.
   ===================================================================== */
CREATE OR ALTER PROCEDURE dbo.usp_GetTestFlagsOnTestCatalogId
    @TenantId       INT,
    @LocationId     INT,
    @TestCatalogId  INT,
    @CheckedOnly    BIT = 0
AS
BEGIN
    SET NOCOUNT ON;

    SELECT  d.TestFlagDefinitionId,
            d.Scope,
            d.SoftFlagNo,
            d.FlagCode,
            d.Description,
            d.DisplayOrder,
            tc.TestCatalogID        AS TestCatalogId,
            tc.TestCode,
            TestCatalogName         = tc.TestName,
            IsChecked               = CAST(CASE WHEN m.IsActive = 1 THEN 1 ELSE 0 END AS BIT),
            m.TestFlagMappingId,
            m.LastModifiedByUserID  AS LastModifiedByUserId,
            m.UpdatedAt
    FROM        dbo.MST_INF_TestCatalog tc
    JOIN        dbo.MST_INF_TestFlagDefinition d
                ON  d.TenantId = tc.TenantId
                AND d.Scope    = CASE WHEN tc.TestKind = 'Panel' THEN 'PANEL' ELSE 'TEST' END
                AND d.IsActive = 1
    LEFT JOIN   dbo.MST_INF_TestFlagMapping m
                ON  m.TenantId             = tc.TenantId
                AND m.LocationId           = @LocationId
                AND m.TestCatalogId        = tc.TestCatalogID
                AND m.TestFlagDefinitionId = d.TestFlagDefinitionId
    WHERE   tc.TenantId      = @TenantId
      AND   tc.TestCatalogID = @TestCatalogId
      AND   (@CheckedOnly = 0 OR m.IsActive = 1)
    ORDER BY ISNULL(d.DisplayOrder, 32767), d.TestFlagDefinitionId;
END
GO
