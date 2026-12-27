# Hosted runners run elevated, so new files default to being owned by Administrators. Dalapp
# (like an ordinary non-elevated user) expects the user to own its private storage. Make this
# process and every child it starts use the user as default owner. Dot-source before Gradle.
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Security.Principal;
public static class DalappTokenOwner {
    [DllImport("advapi32.dll", SetLastError = true)]
    static extern bool OpenProcessToken(IntPtr process, uint access, out IntPtr token);
    [DllImport("advapi32.dll", SetLastError = true)]
    static extern bool SetTokenInformation(IntPtr token, int infoClass, IntPtr info, int length);
    [DllImport("kernel32.dll")] static extern IntPtr GetCurrentProcess();
    [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr handle);
    public static void UseCurrentUser() {
        IntPtr token;
        if (!OpenProcessToken(GetCurrentProcess(), 0x0080 | 0x0008, out token)) throw new System.ComponentModel.Win32Exception();
        byte[] sid = new byte[SecurityIdentifier.MaxBinaryLength];
        SecurityIdentifier user = WindowsIdentity.GetCurrent().User;
        user.GetBinaryForm(sid, 0);
        IntPtr sidMemory = Marshal.AllocHGlobal(sid.Length);
        IntPtr owner = Marshal.AllocHGlobal(IntPtr.Size);
        try {
            Marshal.Copy(sid, 0, sidMemory, sid.Length);
            Marshal.WriteIntPtr(owner, sidMemory);
            if (!SetTokenInformation(token, 4, owner, IntPtr.Size)) throw new System.ComponentModel.Win32Exception();
        } finally { Marshal.FreeHGlobal(owner); Marshal.FreeHGlobal(sidMemory); CloseHandle(token); }
    }
}
'@
[DalappTokenOwner]::UseCurrentUser()
$probe = Join-Path $env:TEMP ('owner-' + [guid]::NewGuid())
New-Item -ItemType Directory $probe | Out-Null
$owner = (Get-Acl $probe).Owner
Remove-Item $probe
Write-Output "New objects are owned by $owner"
if ($owner -ne [Security.Principal.WindowsIdentity]::GetCurrent().Name) { throw "Default owner is still $owner" }
