# Phone access control on the hub MikroTik (the device that terminates WireGuard)
#
# What this does
#   Without it, anything on the WireGuard interface can reach anything else on it, so a phone could try the router of
#   another customer. With it, traffic going from the VPN interface back out of the VPN interface is dropped unless the
#   server has written an accept rule for that exact phone and router in the chain "aramtek-vpn".
#   The server writes and removes those rules by itself (src/vpn.js). You run this file once.
#
# Before you run it
#   1. The server needs WG_FIREWALL=1 in /etc/isp/server.env, then restart isp-server. On start it writes the rules for
#      every phone that is allowed. Do this FIRST: if the drop rule below is in place before the rules exist, phones
#      lose access to their routers until the server has written them.
#   2. The REST user the server uses (WG_ROUTEROS_USER) must be allowed to change /ip firewall filter. That is the
#      "write" policy. Check it with:  /user print detail where name=<that user>
#      That gives anyone who gets into the server control of the hub's firewall, not just of its WireGuard peers.
#      Prefer a separate user group for it, limited to this one device's REST access, with a long random password.
#   3. Look at your existing rules first:  /ip firewall filter print
#      Order matters. The three rules below must sit ABOVE any rule that accepts traffic on the VPN interface and above
#      the rule that accepts the server's own traffic. place-before=0,1,2 puts them at the very top.
#      This file has not been run against a real hub by the person who wrote it. Do it when you can undo it.
#   4. Replace wg-isp if your interface has another name (WG_INTERFACE).
#
# What it does not do
#   It does not cut a phone that is already connected when its licence ends. That is done by removing the phone's
#   WireGuard peer, which the server does within a minute (VPN_SWEEP_SECONDS).
#
/ip firewall filter
add chain=forward action=accept connection-state=established,related in-interface=wg-isp out-interface=wg-isp \
    place-before=0 comment="aramtek: replies between VPN peers"
add chain=forward action=jump jump-target=aramtek-vpn in-interface=wg-isp out-interface=wg-isp \
    place-before=1 comment="aramtek: per-phone access (rules written by the server)"
add chain=forward action=drop in-interface=wg-isp out-interface=wg-isp \
    place-before=2 comment="aramtek: nothing else between VPN peers"

# To check:   /ip firewall filter print where chain=aramtek-vpn
#             (one accept rule per phone and router, comment "aramtek-vpn:<phone>><router>")
# To undo:    /ip firewall filter remove [find where comment~"^aramtek"]
