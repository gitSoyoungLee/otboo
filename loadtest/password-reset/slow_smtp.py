"""
느린 가짜 SMTP 서버 (실제 메일을 보내지 않는다).

DATA 수신을 마친 뒤 --delay 초 동안 기다렸다가 250 응답을 준다 → "메일 서버가 느려진 상황" 재현.
연결마다 스레드를 쓰므로 동시에 여러 메일을 받을 수 있다(서버 자체가 병목이 되지 않게).

사용법: python -I slow_smtp.py --port 2525 --delay 2 --log received.log
"""
import argparse
import socketserver
import threading
import time

lock = threading.Lock()
received = 0


class Handler(socketserver.StreamRequestHandler):
    def send(self, line):
        self.wfile.write((line + '\r\n').encode())
        self.wfile.flush()

    def handle(self):
        global received
        self.send('220 slow-smtp ready')
        in_data = False
        while True:
            raw = self.rfile.readline()
            if not raw:
                return
            line = raw.decode('utf-8', errors='ignore').rstrip('\r\n')
            if in_data:
                if line == '.':
                    in_data = False
                    time.sleep(self.server.delay)  # 느린 메일 서버
                    with lock:
                        received += 1
                        n = received
                    with open(self.server.log, 'a') as f:
                        f.write(f'{time.time():.3f} {n}\n')
                    self.send('250 OK queued')
                continue
            cmd = line[:4].upper()
            if cmd in ('EHLO', 'HELO'):
                self.send('250 slow-smtp')
            elif cmd in ('MAIL', 'RCPT', 'RSET', 'NOOP'):
                self.send('250 OK')
            elif cmd == 'DATA':
                in_data = True
                self.send('354 End data with <CR><LF>.<CR><LF>')
            elif cmd == 'QUIT':
                self.send('221 Bye')
                return
            else:
                self.send('250 OK')


class Server(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address = True


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('--port', type=int, default=2525)
    ap.add_argument('--delay', type=float, default=2.0)
    ap.add_argument('--log', default='received.log')
    a = ap.parse_args()
    srv = Server(('127.0.0.1', a.port), Handler)
    srv.delay, srv.log = a.delay, a.log
    open(a.log, 'w').close()
    print(f'slow smtp on {a.port}, delay={a.delay}s', flush=True)
    srv.serve_forever()
