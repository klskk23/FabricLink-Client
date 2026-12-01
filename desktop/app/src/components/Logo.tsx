import logo from "../assets/logo.png";

/** FabricLink mark: the app icon. */
export function Logo({ className }: { className?: string }) {
  return <img src={logo} className={className} alt="FabricLink" draggable={false} />;
}
