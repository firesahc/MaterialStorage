# 沿 mountinfo 的 parent ID 从根向下走。较浅的覆盖层会隐藏旧层更深的子挂载。
function Get-FuseMountView([string[]]$Lines, [string]$Path) {
    $nodes = @{}
    foreach ($line in $Lines) {
        $parts = $line.Split(' ')
        if ($parts.Count -lt 10) { throw "mountinfo 行不完整" }
        $target = $parts[4]
        if ($target -ne '/' -and $Path -cne $target -and
                !$Path.StartsWith("$target/", [StringComparison]::Ordinal)) { continue }
        $sep = [Array]::IndexOf($parts, '-')
        if ($sep -lt 6 -or $parts.Length -lt $sep + 4) { throw 'mountinfo 分隔符异常' }
        $nodes.Add($parts[0], [pscustomobject]@{
            Id = $parts[0]; Parent = $parts[1]; Root = $parts[3]
            Target = $target; Type = $parts[$sep + 1]
        })
    }
    $roots = @($nodes.Values | Where-Object { $_.Target -eq '/' -and !$nodes.ContainsKey($_.Parent) })
    if ($roots.Count -ne 1) { throw "无法确定 $Path 的唯一根挂载" }
    $node = $roots[0]
    while ($true) {
        $children = @($nodes.Values | Where-Object { $_.Parent -eq $node.Id } | Sort-Object { $_.Target.Length })
        if (!$children.Count) { return $node }
        if ($children.Count -gt 1 -and $children[0].Target -ceq $children[1].Target) {
            throw "同一层存在多条挂载，无法确定可见视图 $Path"
        }
        $node = $children[0]
    }
}
