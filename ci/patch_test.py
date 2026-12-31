"""lets the drive test mount on macOS and Windows too, and prints which address of localhost the system's client is using"""
p = 'src/peergos/server/tests/WebdavTests.java'
s = open(p, encoding='utf-8', newline='').read().replace('\r\n', '\n')
a = '''        if (!os.contains("linux"))
            return;

        String username = generateUsername();'''
assert s.count(a) == 1
s = s.replace(a, '        String username = generateUsername();')
b = '            Path home = Path.of(mount.getMountPoint()).resolve(username);\n'
assert s.count(b) == 1
s = s.replace(b, b + '''            System.out.println("MOUNTED at " + mount.getMountPoint());
            Files.list(Path.of(mount.getMountPoint())).forEach(f -> System.out.println("  sees " + f));
            for (String line : new String(new ProcessBuilder("netstat", "-an").redirectErrorStream(true).start().getInputStream().readAllBytes()).split("\\\\R"))
                if (line.contains(":" + webdavPort + " ") || line.contains("." + webdavPort + " "))
                    System.out.println("  NETSTAT " + line.trim());
''')
open(p, 'w', encoding='utf-8', newline='').write(s)
print('patched')
