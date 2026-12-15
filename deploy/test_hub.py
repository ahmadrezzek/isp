import unittest
import base64
from unittest.mock import patch
import hub

def row(i,owner,role):
    return dict(owner=owner,role=role,pub=base64.b64encode(bytes([i])*32).decode(),
                ip=('10.99.200.' if role=='phone' else '10.99.0.')+str(i))

class HubTest(unittest.TestCase):
    def setUp(self):
        self.rows=[row(2,1,'router'),row(3,2,'router'),row(4,1,'phone'),row(5,2,'phone')]
        hub.previous=None

    def test_isolation(self):
        rules=hub.rules(self.rows)
        self.assertEqual([r for r in rules if r.startswith('-A ARAM_FWD') and r.endswith('ACCEPT')],[
            '-A ARAM_FWD -o wg-isp -s 10.99.200.4 -d 10.99.0.2 -j ACCEPT',
            '-A ARAM_FWD -o wg-isp -s 10.99.0.2 -d 10.99.200.4 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT',
            '-A ARAM_FWD -o wg-isp -s 10.99.200.5 -d 10.99.0.3 -j ACCEPT',
            '-A ARAM_FWD -o wg-isp -s 10.99.0.3 -d 10.99.200.5 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT'])
        self.assertIn('-A ARAM_FWD -j DROP',rules)
        self.assertIn('-A ARAM_IN -j DROP',rules)
        self.assertFalse(any('200.4' in r and '8080' in r for r in rules))

    def test_invalid(self):
        for change in [dict(ip='0.0.0.0/0'),dict(ip='10.99.0.1'),dict(ip='10.99.0.3'),
                       dict(ip='10.99.200.7'),dict(pub=self.rows[1]['pub']),dict(pub='bad'),dict(role='admin')]:
            with self.assertRaises(ValueError):
                hub.validate([{**self.rows[0],**change}]+self.rows[1:],'server')

    def test_reconcile(self):
        state={}
        actions=[]
        def command(*args):
            if args[1]=='show': return 'server'
            actions.append(args[-1])
            if args[-1]=='remove': state.pop(args[4])
            else: state[args[4]]=args[-1]
        with patch.object(hub,'run',command),patch.object(hub,'live',lambda:state.copy()),patch.object(hub,'firewall',lambda rows:actions.append(len(rows))):
            hub.apply(self.rows)
            self.assertEqual(len(state),4)
            actions.clear()
            hub.apply(self.rows)
            self.assertEqual(actions,[4])
            actions.clear()
            hub.apply(self.rows[1:])
            self.assertEqual(actions,[0,'remove',3])
            self.assertEqual(state,hub.validate(self.rows[1:],'server'))
            hub.apply([])
            self.assertEqual(state,{})

    def test_failed_update_does_not_grant(self):
        with patch.object(hub,'run',side_effect=['server',RuntimeError()]),patch.object(hub,'live',return_value={}),patch.object(hub,'firewall') as fw:
            with self.assertRaises(RuntimeError): hub.apply(self.rows)
            fw.assert_called_once_with([])
if __name__=='__main__': unittest.main()
