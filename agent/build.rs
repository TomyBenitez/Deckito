// Embebe el ícono y la versión en el .exe (Windows).
fn main() {
    println!("cargo:rerun-if-changed=assets/deckito.rc");
    println!("cargo:rerun-if-changed=assets/deckito.ico");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows") {
        embed_resource::compile("assets/deckito.rc", embed_resource::NONE)
            .manifest_optional()
            .expect("no se pudo compilar assets/deckito.rc (hace falta el SDK de Windows)");
    }
}
