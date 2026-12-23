//! One bounded queue owns the SQLite connection. No transaction waits on the worker.
use anyhow::{Context, Result};
use std::{path::PathBuf, thread};
use tokio::sync::{mpsc, oneshot};

use crate::store::Store;

type Query = Box<dyn FnOnce(&mut Store) + Send>;

enum Message {
    Query(Query),
    Shutdown(oneshot::Sender<()>),
}
#[derive(Clone)]
pub(crate) struct Db(mpsc::Sender<Message>);

impl Db {
    pub async fn open(path: PathBuf) -> Result<Self> {
        let (tx, mut rx) = mpsc::channel::<Message>(32);
        let (ready, start) = oneshot::channel();
        thread::Builder::new()
            .name("wtbot-sqlite".into())
            .spawn(move || {
                let mut store = match Store::open(&path) {
                    Ok(store) => store,
                    Err(error) => {
                        let _ = ready.send(Err(error));
                        return;
                    }
                };
                if ready.send(Ok(())).is_err() {
                    return;
                }
                while let Some(msg) = rx.blocking_recv() {
                    match msg {
                        Message::Query(job) => job(&mut store),
                        Message::Shutdown(ack) => {
                            drop(store);
                            let _ = ack.send(());
                            return;
                        }
                    }
                }
            })?;
        start.await.context("storage thread did not start")??;
        Ok(Self(tx))
    }

    /// Let already accepted writes finish before releasing the directory lock.
    pub async fn shutdown(self) -> Result<()> {
        let (tx, rx) = oneshot::channel();
        self.0
            .send(Message::Shutdown(tx))
            .await
            .map_err(|_| anyhow::anyhow!("storage thread stopped"))?;
        rx.await.context("storage shutdown interrupted")
    }

    pub async fn run<T: Send + 'static>(
        &self,
        func: impl FnOnce(&mut Store) -> Result<T> + Send + 'static,
    ) -> Result<T> {
        let (tx, rx) = oneshot::channel();
        self.0
            .send(Message::Query(Box::new(move |store| {
                let _ = tx.send(func(store));
            })))
            .await
            .map_err(|_| anyhow::anyhow!("storage thread stopped"))?;
        rx.await.context("storage operation interrupted")?
    }
}
