# ============================================================================
# INFINITY LIS — RabbitMQ Gold Standard Topology Provisioning Script (Windows)
# ============================================================================
# PowerShell equivalent of infinity-lis-rabbitmq-topology.sh
# Idempotent: safe to run repeatedly on any server (dev / stage / prod).
# Uses the RabbitMQ Management HTTP API (port 15672).
# Requires: PowerShell 5.1+ (works on Windows Server 2016+) or PowerShell 7.
#
# Usage (defaults shown):
#   .\infinity-lis-rabbitmq-topology.ps1 `
#       -RabbitHost localhost -RabbitPort 15672 `
#       -RabbitUser guest -RabbitPass guest `
#       -Env dev -AppUser lis-services -AppPass change-me `
#       -MirthUser mirth-lis -MirthPass change-me `
#       -AstmUser astm-server -AstmPass change-me
#
# Topology only (an existing server: add a queue or binding and leave the
# users and their passwords exactly as they are):
#   .\infinity-lis-rabbitmq-topology.ps1 -RabbitHost 192.168.20.254 `
#       -RabbitUser <admin> -RabbitPass <admin-password> -Env dev -SkipUsers
#
# Prod example:
#   .\infinity-lis-rabbitmq-topology.ps1 -RabbitHost mq01.crmc.local `
#       -RabbitUser admin -RabbitPass $secret -Env prod -AppPass $appSecret
#
# VHost default is "infinity-lis-<env>" (NO leading slash). Windows PowerShell
# 5.1 unescapes %2F in URL paths, silently breaking slash-prefixed vhost names.
# Keep the bash script's default in sync, and point all clients (Spring Boot
# spring.rabbitmq.virtual-host, Mirth connections) at the same slash-free name.
#
# Topology summary (identical to the bash version):
#   Exchanges : lis.inbound.x (topic), lis.outbound.x (topic), lis.dlx (topic)
#   Queues    : 10 work queues (quorum) + 10 paired DLQs (quorum)
#   Pattern   : delivery-limit -> dead-letter to lis.dlx with ORIGINAL
#               routing key preserved -> paired .dlq
# ============================================================================

[CmdletBinding()]
param(
    [string]$RabbitHost = "localhost",
    [int]   $RabbitPort = 15672,
    [string]$RabbitUser = "guest",
    [string]$RabbitPass = "guest",
    [ValidateSet("dev","stage","prod")]
    [string]$Env        = "dev",
    [string]$VHost      = "",          # default: /infinity-lis-$Env
    [string]$AppUser    = "lis-services",
    [string]$AppPass    = "change-me",
    [string]$MirthUser  = "mirth-lis",
    [string]$MirthPass  = "change-me",
    [string]$AstmUser   = "astm-server",
    [string]$AstmPass   = "change-me",
    [switch]$IncludePhase2,
    # Do not create users or (re)set their passwords and permissions. Use it on a
    # server that is already provisioned: without it the three users get the
    # passwords given here (default "change-me") and running clients lose access.
    [switch]$SkipUsers
)

$ErrorActionPreference = "Stop"

# NOTE: no leading slash. PowerShell 5.1 / .NET Framework unescapes %2F in URL
# paths (System.Uri "feature"), so slash-prefixed vhosts like /infinity-lis-dev
# get sent as /api/vhosts//infinity-lis-dev and the management API 404s/401s.
# Slash-free vhost names sidestep the bug in every client.
if ([string]::IsNullOrWhiteSpace($VHost)) { $VHost = "infinity-lis-$Env" }

if ($VHost.Contains("/") -and $PSVersionTable.PSVersion.Major -lt 6) {
    throw "VHost '$VHost' contains '/', which Windows PowerShell 5.1 mangles (%2F unescaping bug). Use a slash-free name, or run under PowerShell 7 (pwsh)."
}

$Api      = "http://${RabbitHost}:${RabbitPort}/api"
$VHostEnc = [uri]::EscapeDataString($VHost)

# Basic auth header (PS 5.1-compatible; -Credential forces a challenge round-trip)
# UTF8, not ASCII: non-ASCII password chars must not silently become '?'
# NOTE: Content-Type is NOT in this table - it's a restricted header in .NET
# Framework, and PS 5.1 throws client-side if it's in -Headers on a bodyless
# request (GET /whoami, PUT /vhosts). It's passed via -ContentType only when
# a body is present.
$pair    = "${RabbitUser}:${RabbitPass}"
$token   = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($pair))
$Headers = @{ Authorization = "Basic $token" }

# ---------------------------------------------------------------------------
# Message TTLs / limits per environment (tune as needed)
# ---------------------------------------------------------------------------
switch ($Env) {
    "prod"  { $DlqTtlMs = 1209600000; $DeliveryLimit = 5 }   # 14 days
    "stage" { $DlqTtlMs =  604800000; $DeliveryLimit = 5 }   # 7 days
    default { $DlqTtlMs =  259200000; $DeliveryLimit = 3 }   # 3 days
}

function Invoke-Rmq {
    param(
        [Parameter(Mandatory)][ValidateSet("GET","PUT","POST","DELETE")]
        [string]$Method,
        [Parameter(Mandatory)][string]$Path,
        [object]$Body = $null
    )
    $uri = "$Api$Path"
    try {
        if ($null -ne $Body) {
            $json = $Body | ConvertTo-Json -Depth 10
            Invoke-RestMethod -Method $Method -Uri $uri -Headers $Headers `
                -ContentType "application/json" -Body $json | Out-Null
        } else {
            Invoke-RestMethod -Method $Method -Uri $uri -Headers $Headers | Out-Null
        }
    } catch {
        $status = $null
        if ($_.Exception.Response) { $status = [int]$_.Exception.Response.StatusCode }
        $detail = if ($_.ErrorDetails) { $_.ErrorDetails.Message } else { $_.Exception.Message }
        throw "RMQ API $Method $Path failed (HTTP $status): $detail"
    }
}

Write-Host "==> Provisioning Infinity LIS RabbitMQ topology" -ForegroundColor Cyan
Write-Host "    host=$RabbitHost env=$Env vhost=$VHost"

# ---------------------------------------------------------------------------
# 0. Preflight: verify credentials + administrator tag before touching anything
# ---------------------------------------------------------------------------
try {
    $who = Invoke-RestMethod -Uri "$Api/whoami" -Headers $Headers
} catch {
    $status = $null
    if ($_.Exception.Response) { $status = [int]$_.Exception.Response.StatusCode }
    if ($status -eq 401) {
        throw "Authentication failed for '$RabbitUser' against ${RabbitHost}:${RabbitPort} (HTTP 401) - check password (and that the user isn't loopback-restricted if connecting remotely)."
    }
    throw "Preflight GET $Api/whoami failed before/without an auth verdict: $($_.Exception.Message)"
}
if ($who.tags -notcontains "administrator") {
    throw "User '$($who.name)' has tags [$($who.tags -join ',')] but needs 'administrator' to provision vhosts/users/topology."
}
Write-Host "    authenticated as $($who.name) [administrator]"

# ---------------------------------------------------------------------------
# 1. VHost + application user
# ---------------------------------------------------------------------------
Invoke-Rmq PUT "/vhosts/$VHostEnc"

# Explicit self-grant: if the vhost pre-existed (created via rabbitmqctl or an
# earlier run), the provisioning admin may have no permissions on it, and every
# exchange/queue declare would 401 with not_authorized despite the admin tag.
Invoke-Rmq PUT "/permissions/$VHostEnc/$RabbitUser" @{
    configure = ".*"
    write     = ".*"
    read      = ".*"
}
Write-Host "    vhost OK (provisioner permissions granted)"

if (-not $SkipUsers) {
Invoke-Rmq PUT "/users/$AppUser" @{ password = $AppPass; tags = "" }
Invoke-Rmq PUT "/permissions/$VHostEnc/$AppUser" @{
    configure = '^$'          # app user cannot alter topology
    write     = '^lis\..*'
    read      = '^lis\..*'
}
Write-Host "    app user OK (no configure rights - topology is script-managed only)"

# ---------------------------------------------------------------------------
# 1b. Interface-engine users (least privilege, per engine)
# ---------------------------------------------------------------------------
# mirth-lis: publish inbound only; consume HL7-instrument, sendout, EHR-results
Invoke-Rmq PUT "/users/$MirthUser" @{ password = $MirthPass; tags = "" }
Invoke-Rmq PUT "/permissions/$VHostEnc/$MirthUser" @{
    configure = '^$'
    write     = '^lis\.inbound\.x$'
    read      = '^lis\.(orders\.instrument\.hl7\.outbound|orders\.sendout\.outbound|results\.ehr\.outbound)\.q$'
}
Write-Host "    user $MirthUser OK (publish inbound.x; consume hl7-instrument/sendout/ehr-results)"

# astm-server: publish inbound only; consume ASTM worklist queue only
Invoke-Rmq PUT "/users/$AstmUser" @{ password = $AstmPass; tags = "" }
Invoke-Rmq PUT "/permissions/$VHostEnc/$AstmUser" @{
    configure = '^$'
    write     = '^lis\.inbound\.x$'
    read      = '^lis\.orders\.instrument\.astm\.outbound\.q$'
}
Write-Host "    user $AstmUser OK (publish inbound.x; consume astm worklist)"
} else {
    Write-Host "    users skipped (-SkipUsers): passwords and permissions unchanged"
}

# ---------------------------------------------------------------------------
# 2. Exchanges
# ---------------------------------------------------------------------------
foreach ($X in @("lis.inbound.x","lis.outbound.x","lis.dlx")) {
    Invoke-Rmq PUT "/exchanges/$VHostEnc/$X" @{
        type        = "topic"
        durable     = $true
        auto_delete = $false
        internal    = $false
    }
    Write-Host "    exchange $X OK"
}

# ---------------------------------------------------------------------------
# 3. Queues + DLQs + bindings
# ---------------------------------------------------------------------------
$Queues = @(
    @{ Name = "lis.adt.ehr.inbound.q";                Exchange = "lis.inbound.x";  Key = "adt.ehr.#" },
    @{ Name = "lis.orders.ehr.inbound.q";             Exchange = "lis.inbound.x";  Key = "orders.ehr.#" },
    @{ Name = "lis.results.instrument.inbound.q"; Exchange = "lis.inbound.x";  Key = "results.instrument.#" },
    @{ Name = "lis.results.sendout.inbound.q";    Exchange = "lis.inbound.x";  Key = "results.sendout.#" },
    @{ Name = "lis.orders.instrument.hl7.outbound.q";       Exchange = "lis.outbound.x"; Key = "orders.instrument.hl7.#" },
    @{ Name = "lis.orders.instrument.astm.outbound.q";      Exchange = "lis.outbound.x"; Key = "orders.instrument.astm.#" },
    @{ Name = "lis.orders.sendout.outbound.q";           Exchange = "lis.outbound.x"; Key = "orders.sendout.#" },
    @{ Name = "lis.results.ehr.outbound.q";               Exchange = "lis.outbound.x"; Key = "results.ehr.#" },
    @{ Name = "lis.qc.instrument.inbound.q";              Exchange = "lis.inbound.x";  Key = "qc.instrument.#" },
    # Analyzer host queries ("which tests for this tube?"). Own lane so a burst of
    # results never delays the answer an analyzer is waiting for (Sysmex: 15 s).
    @{ Name = "lis.queries.instrument.inbound.q";         Exchange = "lis.inbound.x";  Key = "queries.instrument.#" }
)

# Phase-2 lanes (billing charge capture, ELR public health) — provision only
# when explicitly requested:  .\...-topology.ps1 -IncludePhase2
if ($IncludePhase2) {
    $Queues += @(
        @{ Name = "lis.billing.rcm.outbound.q";  Exchange = "lis.outbound.x"; Key = "billing.rcm.#" },
        @{ Name = "lis.results.elr.outbound.q";  Exchange = "lis.outbound.x"; Key = "results.elr.#" }
    )
}

foreach ($Q in $Queues) {
    $Dlq = ($Q.Name -replace '\.q$', '.dlq')

    # --- main work queue (quorum, dead-letters to lis.dlx, capped redeliveries)
    Invoke-Rmq PUT "/queues/$VHostEnc/$($Q.Name)" @{
        durable     = $true
        auto_delete = $false
        arguments   = @{
            "x-queue-type"           = "quorum"
            "x-delivery-limit"       = $DeliveryLimit
            "x-dead-letter-exchange" = "lis.dlx"
            "x-dead-letter-strategy" = "at-least-once"
            "x-overflow"             = "reject-publish"
        }
    }
    # NOTE: no x-dead-letter-routing-key on purpose - the ORIGINAL routing key
    # is preserved, so the DLQ binding below uses the same pattern.

    # --- paired DLQ / parking lot (quorum, TTL so it can't grow forever)
    Invoke-Rmq PUT "/queues/$VHostEnc/$Dlq" @{
        durable     = $true
        auto_delete = $false
        arguments   = @{
            "x-queue-type"   = "quorum"
            "x-message-ttl"  = $DlqTtlMs
            "x-overflow"     = "reject-publish"
        }
    }

    # --- bindings (POST is idempotent-enough: duplicate identical bindings
    #     with same key+args are collapsed by RabbitMQ)
    Invoke-Rmq POST "/bindings/$VHostEnc/e/$($Q.Exchange)/q/$($Q.Name)" @{ routing_key = $Q.Key }
    Invoke-Rmq POST "/bindings/$VHostEnc/e/lis.dlx/q/$Dlq"              @{ routing_key = $Q.Key }

    Write-Host "    queue $($Q.Name) + $Dlq OK (bind: $($Q.Key))"
}

# ---------------------------------------------------------------------------
# 3b. Extra bindings (same queue, additional routing-key patterns)
# ---------------------------------------------------------------------------
# Outreach/client results (Wellsky, eCW, ...) share the EHR results queue -
# Mirth routes per destination by location/site ID in the payload. Distinct
# key keeps provenance and lets us split into a dedicated queue later with
# zero publisher changes. DLX binding mirrors it so dead-lettered client
# results (original key preserved) still land in the paired DLQ.
Invoke-Rmq POST "/bindings/$VHostEnc/e/lis.outbound.x/q/lis.results.ehr.outbound.q" @{ routing_key = "results.client.#" }
Invoke-Rmq POST "/bindings/$VHostEnc/e/lis.dlx/q/lis.results.ehr.outbound.dlq"      @{ routing_key = "results.client.#" }
Write-Host "    extra binding results.client.# -> lis.results.ehr.outbound.q OK"

Write-Host "==> Topology provisioning complete for $VHost" -ForegroundColor Green

# ============================================================================
# ROUTING KEY REFERENCE (publishers use these concrete keys)
# ============================================================================
#
# lis.inbound.x  (publishers: Mirth Connect, ASTM socket server)
#   adt.ehr.a04                   -> lis.adt.ehr.inbound.q      (register)
#   adt.ehr.a08                   -> lis.adt.ehr.inbound.q      (demographics update)
#   adt.ehr.a40                   -> lis.adt.ehr.inbound.q      (PATIENT MERGE —
#                                    re-point ExternalSystemMRN, audit trail;
#                                    dedicated consumer logic, NOT a plain insert)
#   orders.ehr.new                -> lis.orders.ehr.inbound.q   (ORM NW, Falcon)
#   orders.ehr.update             -> lis.orders.ehr.inbound.q   (ORM XO)
#   orders.ehr.cancel             -> lis.orders.ehr.inbound.q   (ORM CA/DC)
#   orders.ehr.client             -> lis.orders.ehr.inbound.q   (Wellsky/eCW OP)
#   results.instrument.astm       -> lis.results.instrument.inbound.q  (patient)
#   results.instrument.astm.qc    -> lis.results.instrument.inbound.q  (QC from ASTM
#                                    analyzers; header messageType=QC_RESULT, the
#                                    Core LIS consumer keeps it out of patient filing)
#   queries.instrument.astm       -> lis.queries.instrument.inbound.q  (host query;
#                                    Core LIS answers on orders.instrument.astm.worklist)
#   results.instrument.hl7        -> lis.results.instrument.inbound.q  (patient)
#   results.sendout.oru           -> lis.results.sendout.inbound.q
#   qc.instrument.hl7             -> lis.qc.instrument.inbound.q  (QC specimens ->
#                                    QC engine, NEVER patient filing; the ASTM
#                                    server no longer publishes here)
#   NOTE: publisher (ASTM server / Mirth) decides patient-vs-QC at the
#   routing-key level by inspecting the specimen/QC flag in the raw message.
#
# lis.outbound.x (publisher: Core LIS / Spring Boot)
#   Core LIS picks the protocol segment (hl7|astm) from the instrument
#   registry - one queue per interface engine, so Mirth and the ASTM server
#   are NEVER competing consumers on the same queue.
#   orders.instrument.hl7.worklist  -> lis.orders.instrument.hl7.outbound.q  (Mirth: most analyzers)
#   orders.instrument.hl7.cancel    -> lis.orders.instrument.hl7.outbound.q
#   orders.instrument.astm.worklist -> lis.orders.instrument.astm.outbound.q (ASTM server:
#   orders.instrument.astm.cancel   -> lis.orders.instrument.astm.outbound.q  ASTM analyzers incl.
#                                                                             blood bank OrthoVision)
#   orders.sendout.orm            -> lis.orders.sendout.outbound.q  (ref lab order)
#   results.ehr.final             -> lis.results.ehr.outbound.q   (final ORU^R01;
#                                    parent-child via ORC-8 for micro/reflex)
#   results.ehr.prelim            -> lis.results.ehr.outbound.q   (micro prelims)
#   results.ehr.corrected         -> lis.results.ehr.outbound.q
#   results.ehr.status            -> lis.results.ehr.outbound.q   (collected etc.)
#   results.ehr.reject            -> lis.results.ehr.outbound.q   (specimen rejected/
#                                    QNS/hemolyzed -> RECOLLECT notification to EHR)
#
# Phase-2 (INCLUDE_PHASE2=true):
#   billing.rcm.dft               -> lis.billing.rcm.outbound.q  (DFT^P03 charge
#                                    capture on release, CPT from TestCatalog)
#   results.elr.reportable        -> lis.results.elr.outbound.q  (public health ELR,
#                                    filtered tap off the result-release event)
#
# ============================================================================
# WINDOWS SERVER NOTES
# ============================================================================
# 1. Run from an elevated PowerShell if execution policy blocks scripts:
#      Set-ExecutionPolicy -Scope Process RemoteSigned
# 2. RabbitMQ on Windows runs as a service ("RabbitMQ"); management plugin:
#      & "$env:ProgramFiles\RabbitMQ Server\rabbitmq_server-*\sbin\rabbitmq-plugins.bat" enable rabbitmq_management
# 3. Never pass prod passwords as plain -RabbitPass on the command line in
#    shared servers; pull from a secret store or use Read-Host -AsSecureString
#    and convert just-in-time.
# 4. Consumer configuration (Spring AMQP application.yml) is identical to the
#    bash version - see infinity-lis-rabbitmq-topology.sh routing/consumer
#    reference block; the broker topology is OS-agnostic.
# 5. Broker-level settings go in %APPDATA%\RabbitMQ\rabbitmq.conf (service
#    account profile), e.g.:
#      disk_free_limit.absolute = 5GB
#      vm_memory_high_watermark.relative = 0.6
# ============================================================================