import React from 'react';
import { Radio, LogOut, Shield, User } from 'lucide-react';
import ProbesManagement from './ProbesManagement';

/**
 * Dashboard della modalità "solo Probe Manager" (VITE_CONCERN_MODE=probes):
 * nessun monitoraggio locale, quindi niente Start/Stop né schede di Concern.
 */
function ProbesOnlyDashboard({ logout, isAdmin, username, role }) {
  return (
    <div className="dashboard">
      <header className="dashboard-header">
        <div className="header-content">
          <h1><Radio /> Concern Probe Manager</h1>
          <div className="header-controls">
            <div className="user-badge" title={`Logged in as ${username}`}>
              {role === 'ADMIN' ? <Shield size={14} /> : <User size={14} />}
              <span>{username}</span>
              <span className={`role-pill ${role === 'ADMIN' ? 'admin' : 'user'}`}>{role}</span>
            </div>
            <button onClick={logout} className="btn-logout" title="Sign out">
              <LogOut size={18} />
            </button>
          </div>
        </div>
      </header>
      <div className="tab-content" style={{ paddingTop: '1.5rem' }}>
        <ProbesManagement isAdmin={isAdmin} />
      </div>
    </div>
  );
}

export default ProbesOnlyDashboard;
