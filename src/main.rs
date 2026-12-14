mod cli;

use clap::Parser;

#[tokio::main]
async fn main() {
    let cli = cli::Cli::parse();
    if let Err(error) = cli::run(cli).await {
        eprintln!("error: {error}");
        std::process::exit(1);
    }
}
