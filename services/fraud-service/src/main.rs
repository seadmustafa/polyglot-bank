use std::net::SocketAddr;

use fraud_service::model::FraudModel;
use fraud_service::{AppState, FraudGrpcService, Info, fraud, router};
use tokio::net::TcpListener;
use tonic::transport::Server;
use tracing_subscriber::EnvFilter;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    tracing_subscriber::fmt()
        .json()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .init();

    let addr: SocketAddr = std::env::var("LISTEN_ADDR")
        .unwrap_or_else(|_| "0.0.0.0:8084".to_owned())
        .parse()?;
    let grpc_addr: SocketAddr = std::env::var("GRPC_LISTEN_ADDR")
        .unwrap_or_else(|_| "0.0.0.0:9090".to_owned())
        .parse()?;

    // The model is compiled in and checked against its metadata; a model that fails to load
    // is a broken build, so the service refuses to start rather than run without it.
    let model = FraudModel::embedded()?;
    tracing::info!(model_version = model.version(), "fraud model loaded");
    let state = AppState::new(
        Info {
            service: std::env::var("SERVICE_NAME").unwrap_or_else(|_| "fraud-service".to_owned()),
            version: std::env::var("SERVICE_VERSION")
                .unwrap_or_else(|_| env!("CARGO_PKG_VERSION").to_owned()),
        },
        model,
    );

    let listener = TcpListener::bind(addr).await?;
    tracing::info!(%addr, %grpc_addr, "listening");
    state.set_ready(true);

    let grpc = FraudGrpcService::from(&state);
    let http_server =
        axum::serve(listener, router(state.clone())).with_graceful_shutdown(shutdown_signal());
    let grpc_server = Server::builder()
        .add_service(fraud::fraud_service_server::FraudServiceServer::new(grpc))
        .serve_with_shutdown(grpc_addr, shutdown_signal());
    let ((), ()) = tokio::try_join!(
        async { http_server.await.map_err(std::io::Error::other) },
        async { grpc_server.await.map_err(std::io::Error::other) }
    )?;
    state.set_ready(false);
    Ok(())
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut sig) => {
                sig.recv().await;
            }
            Err(err) => {
                tracing::warn!(%err, "cannot listen for SIGTERM");
                std::future::pending::<()>().await;
            }
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        () = ctrl_c => {},
        () = terminate => {},
    }
}
