// SPDX-License-Identifier: GPL-3.0-or-later
mod bus;
mod contract;
use anyhow::{Context, Result, bail, ensure};
use contract::Realm;
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    env, fs,
    io::{self, BufRead, Write},
    os::{
        fd::{FromRawFd, OwnedFd},
        unix::fs::{MetadataExt, PermissionsExt},
    },
    path::Path,
    sync::atomic::{AtomicBool, Ordering},
    time::Duration,
};
use xr_component_ipc::SeqPacket;

fn inherited(number: &str) -> Result<SeqPacket> {
    let fd: i32 = number.parse()?;
    ensure!(fd >= 3, "invalid private channel");
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFD) };
    ensure!(
        flags >= 0 && unsafe { libc::fcntl(fd, libc::F_SETFD, flags | libc::FD_CLOEXEC) } == 0,
        "invalid private descriptor"
    );
    SeqPacket::from_connected_fd(unsafe { OwnedFd::from_raw_fd(fd) })
}
fn client(path: &Path) -> Result<()> {
    let socket = SeqPacket::connect(path)?;
    socket.send_nowait(
        &json!({"op":"hello","version":1,"capabilities":["status","schedule","request_gate","open_app"]}),
    )?;
    let response = socket.recv(3000)?.context("negotiation timed out")?;
    ensure!(response.message["ok"] == true, "negotiation failed");
    let mut input = io::stdin().lock();
    loop {
        let mut line = String::new();
        use std::io::Read;
        if Read::by_ref(&mut input).take(2049).read_line(&mut line)? == 0 {
            break;
        }
        ensure!(
            line.len() <= 2048 && line.ends_with('\n'),
            "oversized client request"
        );
        let request: Value = serde_json::from_str(&line)?;
        socket.send_nowait(&request)?;
        let reply = socket.recv(3000)?.context("request timed out")?;
        ensure!(reply.fds.is_empty(), "unexpected descriptors");
        println!("{}", reply.message);
        io::stdout().flush()?;
    }
    Ok(())
}
static STOP: AtomicBool = AtomicBool::new(false);

extern "C" fn stop(_: libc::c_int) {
    STOP.store(true, Ordering::Relaxed);
}

struct Bound<'a>(&'a Path, u64);
impl Drop for Bound<'_> {
    fn drop(&mut self) {
        if fs::symlink_metadata(self.0).is_ok_and(|metadata| metadata.ino() == self.1) {
            let _ = fs::remove_file(self.0);
        }
    }
}
fn main() -> Result<()> {
    let args: Vec<_> = env::args().skip(1).collect();
    ensure!(
        args.len() >= 2,
        "use xr-synapse serve|client SOCKET [--gate-fd FD] [--adapter REALM=FD]"
    );
    let path = Path::new(&args[1]);
    if args[0] == "client" && args.len() == 2 {
        return client(path);
    }
    ensure!(args[0] == "serve", "unknown mode");
    let metadata = fs::symlink_metadata(path.parent().context("socket parent required")?)?;
    ensure!(
        metadata.is_dir()
            && metadata.uid() == unsafe { libc::geteuid() }
            && metadata.mode() & 0o077 == 0,
        "socket requires owned private directory"
    );
    let mut bus = bus::Bus::default();
    let mut taken = std::collections::BTreeSet::<i32>::new();
    let mut extra = args[2..].chunks_exact(2);
    for pair in &mut extra {
        let (realm, fd) = match pair[0].as_str() {
            "--gate-fd" => (None, pair[1].as_str()),
            "--adapter" => {
                let (realm, fd) = pair[1].split_once('=').context("adapter needs realm=fd")?;
                (
                    Some(Realm::deserialize(serde_json::Value::String(
                        realm.to_owned(),
                    ))?),
                    fd,
                )
            }
            _ => bail!("unknown channel option"),
        };
        ensure!(taken.insert(fd.parse()?), "descriptor reused");
        let channel = inherited(fd)?;
        if let Some(realm) = realm {
            bus.add(realm, channel)?
        } else {
            ensure!(bus.gate.replace(channel).is_none(), "duplicate gate")
        }
    }
    ensure!(extra.remainder().is_empty(), "missing channel argument");
    unsafe { libc::umask(0o077) };
    for signal in [libc::SIGINT, libc::SIGTERM, libc::SIGHUP] {
        ensure!(
            unsafe { libc::signal(signal, stop as *const () as libc::sighandler_t) }
                != libc::SIG_ERR,
            "could not install shutdown handler"
        );
    }
    let listener = SeqPacket::listen(path)?;
    let _bound = Bound(path, fs::symlink_metadata(path)?.ino());
    fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
    while !STOP.load(Ordering::Relaxed) {
        if let Ok(Some(peer)) = listener.accept() {
            bus.connect(peer);
        }
        bus.tick();
        std::thread::sleep(Duration::from_millis(5));
    }
    Ok(())
}
