#!/usr/bin/perl
# 容器内入口。外部不得传入文件路径或控制命令。每个连接只转交一个
# zINSTREAM 数据流或一次只读健康检查。协议错误时断开，调用方须拒绝写入。
use strict;
use warnings;
use IO::Socket::UNIX;
use IO::Socket::INET;
use IO::Select;
use POSIX ':sys_wait_h';

# 仅处理定长二进制段，拒绝早退。文件内容不进入日志，最大中间缓冲 64 KiB。
sub take {
    my ($socket, $size) = @_;
    my $data = '';
    while (length($data) < $size) {
        sysread($socket, $data, $size - length($data), length($data)) or die;
    }
    return $data;
}

sub send_all {
    my ($socket, $data) = @_;
    my $sent = 0;
    while ($sent < length($data)) {
        my $count = syswrite($socket, $data, length($data) - $sent, $sent) or die;
        $sent += $count;
    }
}

sub terminated {
    my ($socket, $limit) = @_;
    my $data = '';
    while (length($data) < $limit) {
        my $value = take($socket, 1);
        return $data if $value eq "\0";
        $data .= $value;
    }
    die;
}

sub request {
    my ($client) = @_;
    alarm 20;
    my $command = terminated($client, 12);
    return unless $command eq 'zINSTREAM' || $command eq 'zPING' || $command eq 'zVERSION';
    my $engine = IO::Socket::UNIX->new(Peer => '/tmp/clamd.sock') or die;
    send_all($engine, $command . "\0");
    if ($command eq 'zINSTREAM') {
        my $budget = 32 * 1024 * 1024;
        while (1) {
            my $prefix = take($client, 4);
            my $length = unpack('N', $prefix);
            return if $length > $budget;
            $budget -= $length;
            send_all($engine, $prefix);
            last if $length == 0;
            while ($length) {
                my $size = $length > 65536 ? 65536 : $length;
                send_all($engine, take($client, $size));
                $length -= $size;
            }
        }
    }
    # 不转发零长块之后的任何数据，避免在连接内追加其他命令。
    my $response = terminated($engine, 1024);
    send_all($client, $response . "\0");
}

# 读取 daily 官方库头的构建时间。即使服务常驻超过七天，也要在超期后停止接收。
# 运行期间只读挂载固定签名卷。更新器必须先停止本服务，再更换签名。
my ($daily) = grep { -f $_ } qw(/var/lib/clamav/daily.cld /var/lib/clamav/daily.cvd);
open my $database, '<', $daily or die "No daily database\n";
my $header = take($database, 512);
close $database;
my $stamp = (split /:/, $header)[8];
$stamp =~ s/\s+$//;
die "Invalid database timestamp\n" unless $stamp =~ /^\d{10}$/ && $stamp <= time + 3600;
my $expiry = $stamp + 7 * 86400;
my $daemon = fork();
die unless defined $daemon;
if (!$daemon) {
    exec '/usr/sbin/clamd', '-c', '/opt/clamd.conf', '--fail-if-cvd-older-than=7';
    die "ClamD not started\n";
}
$SIG{TERM} = sub { kill 'TERM', $daemon; exit 0; };
my $server = IO::Socket::INET->new(LocalPort => 3310, Proto => 'tcp', Listen => 12, ReuseAddr => 1) or die;
my $selector = IO::Select->new($server);
my $active = 0;
while (time < $expiry) {
    while ((my $finished = waitpid(-1, WNOHANG)) > 0) {
        die "ClamD stopped\n" if $finished == $daemon;
        $active--;
    }
    next unless $selector->can_read(1);
    my $client = $server->accept() or next;
    if ($active < 8 && time < $expiry) {
        my $child = fork();
        if (defined $child && !$child) {
            $SIG{TERM} = 'DEFAULT';
            close $server;
            eval { request($client) };
            exit 0;
        }
        $active++ if defined $child;
    }
    close $client;
}
kill 'TERM', $daemon;
die "Refresh signatures before restarting\n";
