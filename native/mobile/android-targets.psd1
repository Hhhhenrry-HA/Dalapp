@{
    Ndk = '28.2.13676358'
    BuildTools = '36.0.0'
    ProxyVersion = 'v1.19.27'
    Targets = @{
        'aarch64-linux-android' = @{
            Abi = 'arm64-v8a'
            Machine = 'AArch64'
            Bits = 64
            Proxy = 'arm64-v8'
        }
        'x86_64-linux-android' = @{
            Abi = 'x86_64'
            Machine = 'Advanced Micro Devices X86-64'
            Bits = 64
            Proxy = 'amd64'
        }
        'armv7-linux-androideabi' = @{
            Abi = 'armeabi-v7a'
            Machine = 'ARM'
            Bits = 32
            Clang = 'armv7a-linux-androideabi'
            Proxy = 'armv7'
        }
        'i686-linux-android' = @{
            Abi = 'x86'
            Machine = 'Intel 80386'
            Bits = 32
            Proxy = '386'
        }
    }
}
