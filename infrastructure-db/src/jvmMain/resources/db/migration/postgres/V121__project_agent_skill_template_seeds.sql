CREATE TABLE project_agent_skill_template_seeds (
    project_id VARCHAR(255) NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    template_name VARCHAR(64) NOT NULL,
    PRIMARY KEY (project_id, template_name)
);
