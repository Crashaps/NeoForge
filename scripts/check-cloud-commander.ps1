[CmdletBinding(DefaultParameterSetName = 'FromSource')]
param(
    [Parameter(Mandatory)][string]$Jdk,
    [Parameter(Mandatory, ParameterSetName = 'FromSource')][string]$Installation,
    [Parameter(Mandatory, ParameterSetName = 'FromSource')][string]$ForgeSource,
    [Parameter(Mandatory, ParameterSetName = 'FromBuild')][string]$BuildDirectory,
    [string]$OutputDirectory,
    [ValidateRange(1024, 65535)][int]$Port = 36797,
    [ValidateRange(1024, 65535)][int]$OtherPort = 36793,
    [ValidateSet(2, 4)][int]$Players = 2,
    [ValidateSet('COMMANDER', 'CONSTRUCTED', 'TWO_HEADED_GIANT', 'PLANECHASE', 'ARCHENEMY', 'HORDE', 'SEALED', 'DRAFT')]
    [string]$Format = 'COMMANDER',
    [switch]$CheckControls,
    [switch]$CheckReservation,
    [switch]$CheckChat,
    [switch]$CompleteVariant
)

$ErrorActionPreference = 'Stop'
$limited = $Format -in @('SEALED', 'DRAFT')
$checksReconnect = $Format -eq 'COMMANDER' -or $limited
if ($limited -and $Players -ne 2) { throw 'Limited pool checks use the two-seat fixture.' }
if ($CheckReservation -and ($Format -ne 'COMMANDER' -or $Players -ne 2)) {
    throw 'The reservation check needs two Commander seats.'
}
if ($CheckChat -and ($Format -ne 'COMMANDER' -or $Players -ne 2)) {
    throw 'The chat moderation check needs two Commander seats.'
}
$repo = Split-Path $PSScriptRoot -Parent
if (!$OutputDirectory) {
    $OutputDirectory = Join-Path $repo "target/cloud-commander/$([guid]::NewGuid().ToString('N'))"
}
$run = [IO.Path]::GetFullPath($OutputDirectory)
if (Test-Path -LiteralPath $run) { throw "Use a new test directory: $run" }
if ($Port -eq $OtherPort) { throw 'Room ports must be different.' }
if ($Format -eq 'TWO_HEADED_GIANT' -and $Players -ne 4) { throw 'Two-Headed Giant requires four players.' }
$java = (Resolve-Path -LiteralPath (Join-Path $Jdk 'bin/java.exe')).Path
$keytool = (Resolve-Path -LiteralPath (Join-Path $Jdk 'bin/keytool.exe')).Path
if ($PSCmdlet.ParameterSetName -eq 'FromSource') {
    $bundle = (Resolve-Path -LiteralPath $Installation).Path
    & (Join-Path $PSScriptRoot 'build-dedicated-room.ps1') -Jdk $Jdk -Installation $bundle -ForgeSource $ForgeSource -OutputDirectory $run
    $buildPath = $run
} else {
    $buildPath = (Resolve-Path -LiteralPath $BuildDirectory).Path
    New-Item -ItemType Directory $run | Out-Null
}
$build = Get-Content -LiteralPath (Join-Path $buildPath 'room-build.json') -Raw | ConvertFrom-Json
$assets = $build.assets
$classPath = $build.classPath
if (!$classPath -or !(Test-Path -LiteralPath $assets -PathType Container)) {
    throw 'Use the nonportable output from build-dedicated-room.ps1.'
}
$keystore = Join-Path $run 'server.p12'
$certificate = Join-Path $run 'server.cer'
$truststore = Join-Path $run 'trusted-server.p12'
$testPassword = [guid]::NewGuid().ToString('N')

function Invoke-TestKeytool {
    param([string[]]$Arguments)
    $start = [Diagnostics.ProcessStartInfo]::new($keytool)
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.Environment['NEO_ROOM_TEST_PASSWORD'] = $testPassword
    foreach ($item in $Arguments) { $start.ArgumentList.Add($item) }
    $child = [Diagnostics.Process]::Start($start)
    try {
        if (!$child.WaitForExit(20000)) {
            $child.Kill($true)
            throw 'Test certificate command timed out.'
        }
        if ($child.ExitCode -ne 0) { throw 'Test certificate command failed.' }
    } finally {
        $child.Dispose()
    }
}

Invoke-TestKeytool @('-genkeypair', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '2',
    '-dname', 'CN=localhost', '-ext', 'SAN=dns:localhost,ip:127.0.0.1', '-alias', 'room',
    '-storetype', 'PKCS12', '-keystore', $keystore, '-storepass:env', 'NEO_ROOM_TEST_PASSWORD')
Invoke-TestKeytool @('-exportcert', '-alias', 'room', '-keystore', $keystore,
    '-storepass:env', 'NEO_ROOM_TEST_PASSWORD', '-file', $certificate)
Invoke-TestKeytool @('-importcert', '-noprompt', '-alias', 'room', '-file', $certificate,
    '-storetype', 'PKCS12', '-keystore', $truststore, '-storepass:env', 'NEO_ROOM_TEST_PASSWORD')

if (!('CloudCommanderOutput' -as [type])) {
    Add-Type -TypeDefinition @'
using System.Collections.Concurrent;
using System.Diagnostics;

public static class CloudCommanderOutput {
    public static BlockingCollection<string> Attach(Process process) {
        var lines = new BlockingCollection<string>();
        process.OutputDataReceived += (_, args) => {
            if (args.Data == null) lines.CompleteAdding();
            else lines.Add(args.Data);
        };
        process.BeginOutputReadLine();
        return lines;
    }
}
'@
}

$processes = [Collections.Generic.List[object]]::new()
function Start-TestProcess($profileName, [string[]]$Arguments, [string[]]$JavaOptions = @(),
        [hashtable]$Environment = @{}) {
    $profile = Join-Path $run $profileName
    New-Item -ItemType Directory -Force $profile | Out-Null
    $start = [Diagnostics.ProcessStartInfo]::new($java)
    $start.WorkingDirectory = $run
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardInput = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $start.StandardOutputEncoding = [Text.Encoding]::UTF8
    $start.StandardErrorEncoding = [Text.Encoding]::UTF8
    $start.Environment['APPDATA'] = Join-Path $profile 'appdata'
    $start.Environment['LOCALAPPDATA'] = Join-Path $profile 'localappdata'
    $start.Environment['USERPROFILE'] = $profile
    foreach ($entry in $Environment.GetEnumerator()) { $start.Environment[$entry.Key] = $entry.Value }
    $vmArguments = @('-Xmx2g', '-Djava.awt.headless=true', '-Dfile.encoding=UTF-8',
            "-Duser.home=$profile", "-Dforge.assetsDir=$assets/",
            '--add-opens=java.base/java.util=ALL-UNNAMED', '--add-opens=java.base/java.lang=ALL-UNNAMED') +
            $JavaOptions + @('-cp', $classPath, 'forge.neo.NeoMain') + $Arguments
    foreach ($item in $vmArguments) {
        $start.ArgumentList.Add($item)
    }
    $process = [Diagnostics.Process]::Start($start)
    $process.StandardInput.AutoFlush = $true
    $record = @{ Name = $profileName; Process = $process; Lines = [CloudCommanderOutput]::Attach($process)
        ErrorOutput = $process.StandardError.ReadToEndAsync() }
    $processes.Add($record)
    return $record
}

function Read-Until($record, [string]$Prefix, [datetime]$Deadline) {
    do {
        $line = $null
        $remaining = [int][Math]::Max(0, ($Deadline - [datetime]::UtcNow).TotalMilliseconds)
        if (!$record.Lines.TryTake([ref]$line, $remaining)) {
            throw "$($record.Name) did not report $Prefix. See profiles at $run."
        }
    } until ($line.StartsWith($Prefix, [StringComparison]::Ordinal))
    return $line
}

function Invoke-RoomOperation([string]$Op, [string]$MemberId, $Target = $room,
        [string]$Id = [guid]::NewGuid().ToString('N')) {
    $request = @{ id = $id; op = $Op }
    if ($MemberId) { $request.memberId = $MemberId }
    $Target.Process.StandardInput.WriteLine(($request | ConvertTo-Json -Compress))
    $deadline = [datetime]::UtcNow.AddSeconds(30)
    do {
        $response = (Read-Until $Target 'ROOM ' $deadline).Substring(5) | ConvertFrom-Json
    } until ($response.id -eq $id)
    return $response
}

function Start-Room([string]$Name, [int]$RoomPort, [int]$Generation, [int]$Seats, [string]$RoomFormat = 'COMMANDER') {
    $roomArgs = @('dedicatedroom', '--bind=127.0.0.1', "--port=$RoomPort", "--room=$Name",
        "--generation=$Generation", "--players=$Seats", "--format=$RoomFormat", "--tls-keystore=$keystore",
        "--profile=$(Join-Path $run $Name)")
    if ($RoomFormat -eq 'SEALED') { $roomArgs += @('--limited-product=FULL', '--sealed-boosters=3') }
    if ($RoomFormat -eq 'DRAFT') { $roomArgs += @('--limited-product=FULL', '--draft-pick-seconds=15') }
    $child = Start-TestProcess $Name $roomArgs -Environment @{ NEO_ROOM_TLS_PASSWORD = $testPassword }
    $ready = (Read-Until $child 'ROOM ' ([datetime]::UtcNow.AddSeconds(90))).Substring(5) | ConvertFrom-Json
    if ($ready.event -ne 'ready' -or $ready.port -ne $RoomPort -or
            ($ready.format -and $ready.format -ne $RoomFormat)) { throw "$Name did not report readiness." }
    return $child
}

function Close-Room($Target) {
    $close = Invoke-RoomOperation -Op 'close' -Target $Target
    if (!$close.ok -or !$Target.Process.WaitForExit(15000) -or $Target.Process.ExitCode -ne 0) {
        throw "$($Target.Name) did not close cleanly."
    }
}

function Assert-AdmissionDenied([string]$Case, [int]$RoomPort, [string]$Ticket, [int]$Version = 1) {
    $tcp = [Net.Sockets.TcpClient]::new()
    try {
        $connect = $tcp.ConnectAsync('127.0.0.1', $RoomPort)
        if (!$connect.Wait(5000)) { throw "$Case TCP connection timed out." }
        $tls = [Net.Security.SslStream]::new($tcp.GetStream())
        try {
            $options = [Net.Security.SslClientAuthenticationOptions]::new()
            $options.TargetHost = 'localhost'
            $policy = [Security.Cryptography.X509Certificates.X509ChainPolicy]::new()
            $policy.TrustMode = [Security.Cryptography.X509Certificates.X509ChainTrustMode]::CustomRootTrust
            $policy.RevocationMode = [Security.Cryptography.X509Certificates.X509RevocationMode]::NoCheck
            $null = $policy.CustomTrustStore.Add($testTrustAnchor)
            $options.CertificateChainPolicy = $policy
            $handshake = $tls.AuthenticateAsClientAsync($options)
            if (!$handshake.Wait(5000)) { throw "$Case TLS handshake timed out." }
            $request = [Text.Encoding]::ASCII.GetBytes("NEOCLOUD/$Version $Ticket`n")
            $tls.Write($request, 0, $request.Length)
            $reader = [IO.StreamReader]::new($tls)
            $response = $reader.ReadLineAsync()
            if (!$response.Wait(5000) -or $response.Result -ne 'DENIED') {
                throw "$Case did not receive the admission denial."
            }
            Write-Host "Verified admission rejection for $Case."
        } finally {
            $tls.Dispose()
        }
    } finally {
        $tcp.Dispose()
    }
}

function Get-JoinTicket([string]$MemberId) {
    $grant = Invoke-RoomOperation 'grant' $MemberId
    if (!$grant.ok -or !$grant.result.ticket) { throw "Room did not grant $MemberId a ticket." }
    return [string]$grant.result.ticket
}

function Assert-OperationSucceeded([string]$Op, [string]$MemberId) {
    $response = Invoke-RoomOperation $Op $MemberId
    if (!$response.ok) { throw "Room operation $Op failed: $($response.error)" }
}

function Assert-GrantDenied([string]$MemberId, [string]$ErrorCode) {
    $response = Invoke-RoomOperation 'grant' $MemberId
    if ($response.ok -or $response.error -ne $ErrorCode) {
        throw "Expected $ErrorCode for member $MemberId."
    }
}

function Assert-ReservationCount([string]$Op, [string]$MemberId, [int]$Count) {
    $response = Invoke-RoomOperation $Op $MemberId
    if (!$response.ok -or $null -eq $response.result.reservationCount -or
            $response.result.reservationCount -ne $Count) {
        throw "Room operation $Op did not produce the expected reservation count $Count."
    }
}

function Wait-RoomStatus([scriptblock]$Condition, [string]$Description) {
    $deadline = [datetime]::UtcNow.AddSeconds(15)
    do {
        $status = Invoke-RoomOperation 'status'
        if ($status.ok -and (& $Condition $status.result)) { return $status.result }
        if ([datetime]::UtcNow -ge $deadline) { throw "Room did not report $Description." }
        Start-Sleep -Milliseconds 100
    } while ($true)
}

try {
    $testTrustAnchor = [Security.Cryptography.X509Certificates.X509Certificate2]::new($certificate)
    $room = Start-Room 'room-profile' $Port 1 $Players $Format
    if ($checksReconnect) {
        $expiringTicket = Get-JoinTicket 'expires-before-connecting'
        $expiryCheckAt = [datetime]::UtcNow.AddSeconds(46)
    }

    $otherRoom = Start-Room 'wrong-room-profile' $OtherPort 2 2
    $firstTicket = Get-JoinTicket 'member-0'
    Assert-AdmissionDenied 'wrong room' $OtherPort $firstTicket
    Close-Room $otherRoom
    Assert-AdmissionDenied 'unsupported protocol version' $Port $firstTicket 2
    if ($CheckControls) {
        $earlyStart = Invoke-RoomOperation 'start'
        if ($earlyStart.ok -or $earlyStart.error -ne 'SEATS_NOT_READY') {
            throw 'An empty room did not reject start as unready.'
        }
        $grantId = [guid]::NewGuid().ToString('N')
        $originalGrant = Invoke-RoomOperation -Op 'grant' -MemberId 'retry-member' -Id $grantId
        $retriedGrant = Invoke-RoomOperation -Op 'grant' -MemberId 'retry-member' -Id $grantId
        $conflict = Invoke-RoomOperation -Op 'status' -Id $grantId
        if (!$originalGrant.ok -or !$retriedGrant.ok -or $retriedGrant.result.ticket -ne $originalGrant.result.ticket -or
                $conflict.ok -or $conflict.error -ne 'ID_REUSED') {
            throw 'Repeated control request did not preserve idempotency.'
        }
        Write-Host 'Verified control request idempotency and conflict rejection.'
        $revoked = Get-JoinTicket 'revoked-member'
        Assert-OperationSucceeded 'revoke' 'revoked-member'
        Assert-AdmissionDenied 'revoked ticket' $Port $revoked
        Assert-GrantDenied 'revoked-member' 'MEMBER_REVOKED'
        Assert-OperationSucceeded 'restore' 'revoked-member'
        $null = Get-JoinTicket 'revoked-member'
        Assert-AdmissionDenied 'old ticket after restore' $Port $revoked
        Write-Host 'Verified revocation and restore.'
    }
    if ($CheckReservation) {
        $outsiderTicket = Get-JoinTicket 'unrelated-member'
        Assert-ReservationCount 'reserve' 'member-1' 1
        $closeWhenHeld = Invoke-RoomOperation 'close_idle'
        if ($closeWhenHeld.ok -or $closeWhenHeld.error -ne 'ROOM_NOT_IDLE') {
            throw 'Idle cleanup closed a room with a held seat.'
        }
        Assert-ReservationCount 'reserve' 'member-1' 1
        Assert-ReservationCount 'unreserve' 'member-1' 0
        Assert-ReservationCount 'unreserve' 'member-1' 0
        Assert-ReservationCount 'reserve' 'revoked-reservation' 1
        Assert-ReservationCount 'revoke' 'revoked-reservation' 0
        Assert-GrantDenied 'revoked-reservation' 'MEMBER_REVOKED'
        Assert-ReservationCount 'reserve' 'member-1' 1
        Write-Host 'Verified idempotent reservation and release through unreserve and revoke.'
    }

    $guests = @()
    $guestFormat = if ($Format -eq 'CONSTRUCTED' -or $limited) { 'ESTANDAR' } else { 'COMMANDER' }
    for ($seat = 0; $seat -lt $Players; $seat++) {
        $guestArgs = @('lobbyguest', "--port=$Port", '--wait=150', "--name=Remote$seat",
            "--format=$guestFormat", "--commander-fixture-seat=$seat", '--cloud-fixture',
            "--cloud-room-format=$Format", "--cloud-room-players=$Players")
        if ($CheckChat) { $guestArgs += '--cloud-chat-fixture' }
        if ($CompleteVariant) { $guestArgs += '--cloud-complete-variant' }
        $trust = @("-Djavax.net.ssl.trustStore=$truststore", '-Djavax.net.ssl.trustStoreType=PKCS12',
            "-Djavax.net.ssl.trustStorePassword=$testPassword")
        $ticket = if ($seat -eq 0) { $firstTicket } else { Get-JoinTicket "member-$seat" }
        $guestEnvironment = @{ NEO_CLOUD_TEST_TICKET = $ticket }
        $guest = Start-TestProcess "guest-$seat" $guestArgs -JavaOptions $trust -Environment $guestEnvironment
        $readyMessage = if ($limited) { 'CLOUD_LIMITED_GATHERING' } else { '[invitado] mazo enviado y listo' }
        $null = Read-Until $guest $readyMessage ([datetime]::UtcNow.AddSeconds(60))
        $guests += $guest
        if ($CheckReservation -and $seat -eq 0) {
            $null = Wait-RoomStatus {
                param($state)
                $state.reservationCount -eq 1 -and $state.seats[0].memberId -eq 'member-0' -and
                    $state.seats[0].connected -and !$state.seats[1].occupied
            } 'an ordinary player and one remaining reserved seat'
            Assert-GrantDenied 'unrelated-member' 'SEATS_RESERVED'
            Assert-AdmissionDenied 'unrelated member when the last seat is reserved' $Port $outsiderTicket
            $overCapacity = Invoke-RoomOperation 'reserve' 'second-reservation'
            if ($overCapacity.ok -or $overCapacity.error -ne 'ROOM_FULL') {
                throw 'The reservation exceeded remaining room capacity.'
            }
        }
        if ($CheckControls -and $seat -eq 0) {
            Assert-OperationSucceeded 'lock'
            Assert-GrantDenied 'new-while-locked' 'ROOM_LOCKED'
            $null = Get-JoinTicket 'member-0'
            Assert-OperationSucceeded 'unlock'
            Write-Host 'Verified lock preserves admitted members and defers new members.'
        }
    }
    Assert-AdmissionDenied 'single-use ticket replay' $Port $firstTicket

    if ($limited) {
        $null = Wait-RoomStatus {
            param($state)
            $state.limitedPhase -eq 'GATHERING' -and @($state.seats | Where-Object { $_.ready -and !$_.hasDeck }).Count -eq 2
        } 'both deckless Limited players ready to deal'
        Assert-OperationSucceeded 'start'
        $poolDeadline = [datetime]::UtcNow.AddSeconds(95)
        if ($Format -eq 'DRAFT') {
            $null = Read-Until $guests[1] 'CLOUD_REQUEST_TICKET' $poolDeadline
            $guests[1].Process.StandardInput.WriteLine((Get-JoinTicket 'member-1'))
            $draftResume = Read-Until $guests[1] 'CLOUD_DRAFT_RESUMED ' $poolDeadline
            Write-Host "Verified draft reconnect with the same private pack. $draftResume"
        }
        $received = @()
        foreach ($guest in $guests) {
            $line = Read-Until $guest 'CLOUD_LIMITED_POOL ' $poolDeadline
            if ($line -notmatch 'cards=(\d+) distinct=(-?\d+) picks=(\d+) timer=(\d+) seat=(-?\d+)') {
                throw 'Limited guest did not report pool evidence.'
            }
            $received += @{ Cards = [int]$Matches[1]; Fingerprint = $Matches[2]
                Picks = [int]$Matches[3]; Timers = [int]$Matches[4]; Seat = [int]$Matches[5] }
        }
        if ($received[0].Fingerprint -eq $received[1].Fingerprint -or
                @($received | Where-Object { $_.Cards -ne 45 }).Count -or
                ($Format -eq 'DRAFT' -and ($received[0].Seat -eq $received[1].Seat -or
                    @($received | Where-Object { ($_.Picks + $_.Timers) -ne 45 }).Count -or
                    $received[0].Picks -lt 1 -or $received[1].Picks -lt 1 -or $received[1].Timers -lt 1))) {
            throw 'Expected two distinct pools from the configured Limited product and draft clock.'
        }
        $null = Read-Until $guests[0] 'CLOUD_LIMITED_OUT_OF_POOL' $poolDeadline
        $null = Read-Until $guests[1] 'CLOUD_LIMITED_READY' $poolDeadline
        $null = Wait-RoomStatus {
            param($state)
            $state.limitedPhase -eq 'BUILDING' -and $state.seats[0].ready -and $state.seats[0].hasDeck -and
                !$state.seats[0].deckLegal -and $state.seats[1].ready -and $state.seats[1].deckLegal
        } 'one legal and one out-of-pool Limited deck'
        $illegal = Invoke-RoomOperation 'start'
        if ($illegal.ok -or $illegal.error -ne 'ILLEGAL_DECK') { throw 'Room accepted an out-of-pool Limited deck.' }
        $guests[0].Process.StandardInput.WriteLine('legal')
        $null = Read-Until $guests[0] 'CLOUD_LIMITED_READY' $poolDeadline
        $null = Wait-RoomStatus {
            param($state)
            @($state.seats | Where-Object { $_.ready -and $_.deckLegal }).Count -eq 2
        } 'both legal Limited decks'
        foreach ($guest in $guests) {
            $guest.Process.StandardInput.WriteLine('verify-private')
            $null = Read-Until $guest 'CLOUD_LIMITED_PRIVATE' ([datetime]::UtcNow.AddSeconds(15))
        }
        Write-Host "Verified $Format private pools, deck privacy and out-of-pool rejection."
        if ($Format -eq 'DRAFT') { Write-Host 'Verified draft pack delivery, manual picks and a server timer pick.' }
    }

    $readyDeadline = [datetime]::UtcNow.AddSeconds(15)
    do {
        $status = Invoke-RoomOperation 'status'
        $readySeats = @($status.result.seats | Where-Object { $_.occupied -and $_.connected -and $_.ready -and $_.hasDeck })
        if ($readySeats.Count -eq $Players) { break }
        if ([datetime]::UtcNow -ge $readyDeadline) { throw 'The authenticated seats did not all become ready.' }
        Start-Sleep -Milliseconds 100
    } while ($true)
    for ($seat = 0; $seat -lt $Players; $seat++) {
        if ($readySeats[$seat].index -ne $seat -or $readySeats[$seat].name -ne "Remote$seat" -or
                ($CheckControls -and $readySeats[$seat].memberId -ne "member-$seat")) {
            throw "Wrong authenticated player in seat $seat."
        }
    }
    if ($CheckReservation) {
        $null = Wait-RoomStatus {
            param($state)
            $null -ne $state.reservationCount -and $state.reservationCount -eq 0 -and
                $state.seats[1].memberId -eq 'member-1' -and $state.seats[1].connected
        } 'the reservation holder claiming its seat'
        Write-Host 'Verified an ordinary player can join while the held seat remains exclusive to its member.'
    }
    if ($CheckChat) {
        Assert-OperationSucceeded 'mute' 'member-0'
        $guests[0].Process.StandardInput.WriteLine('chat-muted')
        $null = Wait-RoomStatus {
            param($state)
            $state.seats[0].muted -and !$state.seats[0].ready
        } 'the post-message readiness barrier while muted'
        Assert-OperationSucceeded 'unmute' 'member-0'
        $guests[0].Process.StandardInput.WriteLine('chat-unmuted')
        $receivedChat = Read-Until $guests[1] 'CLOUD_CHAT_RECEIVED ' ([datetime]::UtcNow.AddSeconds(15))
        if ($receivedChat -ne 'CLOUD_CHAT_RECEIVED cloud-fixture-unmuted') {
            throw 'A muted member delivered chat, or unmuted chat did not reach the other guest.'
        }
        $null = Wait-RoomStatus {
            param($state)
            !$state.seats[0].muted -and $state.seats[0].ready
        } 'ready sender after unmute'
        Write-Host 'Verified muted chat is suppressed and unmuted chat reaches the other guest.'
    }
    $start = Invoke-RoomOperation 'start'
    if (!$start.ok) { throw "Room refused to start: $($start.error)" }

    $deadline = [datetime]::UtcNow.AddSeconds(105)
    if (!$checksReconnect) {
        foreach ($guest in $guests) { $null = Read-Until $guest "CLOUD_FORMAT_READY $Format" $deadline }
        $status = Invoke-RoomOperation 'status'
        if (!$status.ok -or $status.result.state -ne 'IN_MATCH') { throw "$Format did not enter an active match." }
        if ($CheckControls -and !$CompleteVariant) {
            Assert-OperationSucceeded 'kick' 'member-0'
            Assert-GrantDenied 'member-0' 'MEMBER_REVOKED'
            $status = Invoke-RoomOperation 'status'
            if (!$status.ok -or $status.result.seats[0].connected) { throw 'Kicked player retained a live seat.' }
            Write-Host 'Verified active-match kick and readmission restriction.'
        }
        if ($CompleteVariant) {
            $expectedPlayers = if ($Format -eq 'HORDE') { $Players + 1 } else { $Players }
            foreach ($guest in $guests) {
                $result = Read-Until $guest '[invitado] RESULTADO ' $deadline
                if ($result -notmatch '\bok=true\b' -or $result -notmatch "\bplayers=$expectedPlayers\b" -or
                        $result -notmatch '\bfin=true\b') {
                    throw "Cloud variant guest did not complete its match. $result"
                }
            }
        }
        Close-Room $room
        $progress = if ($CompleteVariant) { 'finished their matches' } else { 'received their match views' }
        Write-Host "PASS dedicated cloud ${Format}: $Players TLS guests $progress. Profiles: $run"
        return
    }
    $null = Read-Until $guests[1] 'CLOUD_REQUEST_TICKET' $deadline
    $guests[1].Process.StandardInput.WriteLine((Get-JoinTicket 'member-1'))
    $resume = Read-Until $guests[1] 'CLOUD_RESUMED seat=1 ' $deadline
    Write-Host "Verified active-game reconnect. $resume"
    for ($seat = 0; $seat -lt $Players; $seat++) {
        $result = Read-Until $guests[$seat] '[invitado] RESULTADO ' $deadline
        if ($result -notmatch '\bok=true\b' -or $result -notmatch "\bfixtureSeat=$seat\b" -or
                $result -notmatch "\bplayers=$Players\b" -or $result -notmatch '\bfin=true\b' -or
                ($limited -and $result -notmatch '\bmiMazo=40\b')) {
            throw "Cloud guest $seat did not complete the game. $result"
        }
    }
    $expiryWait = ($expiryCheckAt - [datetime]::UtcNow).TotalMilliseconds
    if ($expiryWait -gt 0) { Start-Sleep -Milliseconds ([int]$expiryWait) }
    Assert-AdmissionDenied 'expired ticket' $Port $expiringTicket
    if ($CheckControls -and !$limited) {
        $resultStatus = Invoke-RoomOperation 'status'
        $outcome = $resultStatus.result.lastResult
        if (!$resultStatus.ok -or $resultStatus.result.state -ne 'FINISHED' -or
                $outcome.matchNumber -ne 1 -or $outcome.winner -ne 'Remote0' -or $outcome.turns -lt 3) {
            throw 'Finished match status did not include the completed outcome.'
        }
        Assert-OperationSucceeded 'rematch'
        $rematch = Invoke-RoomOperation 'status'
        if (!$rematch.ok -or $rematch.result.state -ne 'LOBBY' -or
                @($rematch.result.seats | Where-Object { $_.ready }).Count -ne 0) {
            throw 'Rematch did not return to a lobby with unready players.'
        }
        Write-Host 'Verified rematch resets readiness.'
    }
    Close-Room $room
    Write-Host "PASS dedicated cloud ${Format}: $Players TLS seats played to game end after authenticated reconnect. Profiles: $run"
} finally {
    foreach ($record in $processes) {
        if (!$record.Process.HasExited) { $record.Process.Kill($true) }
        $record.Process.WaitForExit()
        $record.ErrorOutput.GetAwaiter().GetResult() |
            Set-Content -LiteralPath (Join-Path $run "$($record.Name).stderr.log") -Encoding utf8NoBOM
        $record.Process.Dispose()
        $record.Lines.Dispose()
    }
}
