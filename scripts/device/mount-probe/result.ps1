function Assert-MountResult {
    param([string]$OutputText, [string]$Mode, [string]$RunId, [int]$UserId)
    $fields = @{}
    foreach ($line in $OutputText -split '\r?\n') {
        if ($line -cmatch '^INSTRUMENTATION_RESULT: (mode|run|result|uid|pid|root)=(.*)$') {
            $fields.Add($Matches[1], $Matches[2])
        } elseif ($line -cmatch '^INSTRUMENTATION_CODE: (.*)$') {
            $fields.Add('code', $Matches[1])
        } elseif ($line -match '^(INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Error:)') {
            throw "探针启动失败 $line"
        }
    }
    if ($fields.code -cne '-1' -or $fields.result -cne 'completed' -or
        $fields.run -cne $RunId -or $fields.mode -cne $Mode -or
        $fields.pid -notmatch '^[1-9][0-9]*$' -or $fields.uid -notmatch '^[1-9][0-9]*$' -or
        [math]::Floor([long]$fields.uid / 100000) -ne $UserId -or
        [long]$fields.uid % 100000 -lt 10000 -or
        $fields.root -cne "/storage/emulated/$UserId/MCTest") {
        throw '挂载验证未通过或证据不完整，请查看 mount-check.txt'
    }
}
