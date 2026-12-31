import socket, subprocess, sys, threading, time, platform
JAVA = sys.argv[1] if len(sys.argv) > 1 else 'java'
WIN = platform.system() == 'Windows'
port = 21777

class Other:
    """another program's listener; answers OTHER"""
    def __init__(self, addr, port, reuse=False, exclusive=False, v6only=None):
        fam = socket.AF_INET6 if ':' in addr else socket.AF_INET
        self.s = socket.socket(fam, socket.SOCK_STREAM)
        if v6only is not None: self.s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, v6only)
        if reuse: self.s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if exclusive: self.s.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        try:
            self.s.bind((addr, port)); self.s.listen(5)
        except OSError:
            self.s.close(); raise
        threading.Thread(target=self.run, daemon=True).start()
    def run(self):
        while True:
            try: c, _ = self.s.accept()
            except OSError: return
            try:
                c.settimeout(2); c.recv(1000)
                c.sendall(b'HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nOTHER')
            except OSError: pass
            c.close()
    def close(self):
        # closing alone doesn't end an accept on Linux
        try: self.s.shutdown(socket.SHUT_RDWR)
        except OSError: pass
        self.s.close()

def who(addr, port):
    try:
        with socket.create_connection((addr, port), timeout=3) as c:
            c.sendall(b'GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n')
            d = b''
            while True:
                x = c.recv(4096)
                if not x: break
                d += x
            return d.split(b'\r\n\r\n')[-1].decode(errors='replace')[:20]
    except OSError as e:
        return 'refused' if isinstance(e, ConnectionRefusedError) else type(e).__name__

def ours(port):
    p = subprocess.Popen([JAVA, '-cp', '.', 'Ours', str(port)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    return p, p.stdout.readline().strip()

def end(p):
    p.stdin.close(); p.wait(10)

kinds = [('127.0.0.1', dict(addr='127.0.0.1')), ('::1', dict(addr='::1')), ('0.0.0.0', dict(addr='0.0.0.0')),
         (':: v6only', dict(addr='::', v6only=1)), (':: both', dict(addr='::', v6only=0))]
opts = [('plain', {}), ('reuse', dict(reuse=True))] + ([('exclusive', dict(exclusive=True))] if WIN else [])
print(platform.platform())
print(subprocess.run([JAVA, '-cp', '.', 'Ours', '1', 'info'], capture_output=True, text=True).stdout.strip())
print('localhost for a C program:', [x[4][0] for x in socket.getaddrinfo('localhost', 80, type=socket.SOCK_STREAM)])
print('\n== the other program was first')
for kn, k in kinds:
    for on, o in opts:
        port += 1
        try: h = Other(port=port, **k, **o)
        except OSError as e: print(f'{kn:10} {on:9} the other could not: {e}'); continue
        p, line = ours(port)
        print(f'{kn:10} {on:9} {line} -> v4 {who("127.0.0.1", port)}, v6 {who("::1", port)}')
        end(p); h.close()
print('\n== we were first')
for kn, k in kinds:
    for on, o in opts:
        port += 1
        p, line = ours(port)
        try: h = Other(port=port, **k, **o); got = 'got it'
        except OSError as e: h = None; got = f'refused ({e})'
        print(f'{kn:10} {on:9} the other {got} -> v4 {who("127.0.0.1", port)}, v6 {who("::1", port)}')
        end(p)
        if h: h.close()
if WIN:
    print('\n== a port Windows has reserved')
    for fam in ('ipv4', 'ipv6'):
        port += 1
        r = subprocess.run(['netsh', 'int', fam, 'add', 'excludedportrange', 'protocol=tcp', f'startport={port}', 'numberofports=1'], capture_output=True, text=True)
        p, line = ours(port); end(p)
        print(f'{fam}: {r.stdout.strip()} {line}')
    for fam in ('ipv4', 'ipv6'):
        print(subprocess.run(['netsh', 'int', fam, 'show', 'excludedportrange', 'protocol=tcp'], capture_output=True, text=True).stdout)
